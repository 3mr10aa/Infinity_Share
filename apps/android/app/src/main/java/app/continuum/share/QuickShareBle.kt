package app.continuum.share

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import app.infinity.quickshare.p0.QuickShareBleAdvertiser
import app.infinity.quickshare.p0.QuickShareIdentity
import java.util.UUID

/**
 * إعلان ومسح Quick Share على BLE — الواجهة اللي التطبيق شايفها.
 *
 * الاتجاهين مختلفين ومش نفس الـUUID:
 *  - **الإعلان** (`0xFEF3`): بيتولّد ويتسجّل في [QuickShareBleAdvertiser] جوه
 *    `:quickshare-p0`، لأنه محتاج `:discovery-android` (الإعلان الأساسي المختصر
 *    + الإعلان الممتد الظاهر بالاسم). هنا بس بنقرر إمتى يتسجّل، ومتى يتوقف.
 *  - **المسح** (`0xFE2C`): نبضة المُرسِل اللي بتوقّظنا، بنفلترها ببادئة ٣ بايت
 *    `fc 12 8e` على الـservice data.
 *
 * قاعدة الإعلان اتغيّرت في المرحلة دي: مش بنعلن غير لما يكون **فيه مضيف GATT
 * شغال** كمان. قبل كده كنا بنعلن `connectable` والخدمة مش موجودة، فالطرف التاني
 * بيشوفنا، يدوس، ما يلاقيش حاجة، ويرمينا. إعلان من غير باب أسوأ من عدم الإعلان.
 *
 * كل حاجة هنا اختيارية ومقفولة افتراضيًا: لو مفيش صلاحية أو مفيش بلوتوث، بنكتب
 * الحالة وبنسيب المسار الشغال زي ما هو.
 */
object QuickShareBle {
    /** حالة مختصرة للواجهة: "bleOn" / "blePulse" / "bleOff" / فاضي. */
    var note by mutableStateOf("")
        private set

    private val SERVICE_PULSE: UUID = UUID.fromString("0000fe2c-0000-1000-8000-00805f9b34fb")

    private const val WINDOW_MS = 30_000L          // نافذة الخمول بعد آخر نبضة
    private const val TICK_MS = 5_000L

    private val main = Handler(Looper.getMainLooper())

    private var ctx: Context? = null
    private var advertiser: QuickShareBleAdvertiser? = null
    private var scanCallback: ScanCallback? = null

    /**
     * الإعلان شغال فعلًا دلوقتي — مش «المفتاح مفتوح».
     *
     * الفرق مهم لشاشة الاستقبال: المفتاح ممكن يبقى مفتوح والإعلان مش قايم
     * (صلاحية مسحوبة، بلوتوث مقفول، أو `addLocalService` فشل)، وساعتها شاشة
     * بتعرض QR على أساس إننا ظاهرين بتكون بتوعد بحاجة مش موجودة. الشاشة تقرا
     * القيمة دي وتقرر، بدل ما تستنتج من [note].
     */
    var advertising by mutableStateOf(false)
        private set

    private var foreground = true
    private var qrOpen = false

    /** المحرك بيقول إمتى منفذ المستقبل بقى سامع فعلًا. */
    @Volatile
    private var receiverReady = false

    /**
     * مضيف GATT بقى شغال فعلًا = فيه باب. الإعلان مربوط بيه، مش بالمنفذ لوحده:
     * المنفذ ممكن يكون شغال والبلوتوث مقفول أو الصلاحية مش ممنوحة، وساعتها
     * الإعلان بيوعد بحاجة مش موجودة.
     */
    @Volatile
    private var bleHostReady = false
    private var pulseAt = 0L
    private var running = false

    // ---------------------------------------------------------------- الإعداد

    private fun prefs(context: Context) =
        context.getSharedPreferences("infinity", Context.MODE_PRIVATE)

    /**
     * الـtoggle — مقفول افتراضيًا. وبيحتاج كمان نافذة استقبال Quick Share شغالة:
     * إعلان من غير مستقبل بيخلّي الطرف التاني يشوفنا ويجرّب يتصل وما يلاقيش حد.
     */
    fun enabled(context: Context) =
        prefs(context).getBoolean("bleQuickShare", false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("bleQuickShare", value).apply()
        reconcile()
    }

    /** منفذ المستقبل ظهر = مسموح نعلن. بيتنادى من ShareEngine. */
    fun setReceiverReady(ready: Boolean) {
        if (receiverReady == ready) return
        receiverReady = ready
        reconcile()
    }

    /**
     * مضيف GATT بقى شغال = فيه باب يستقبل اللي بيدوس. بيتنادى من ShareEngine
     * بعد ما يقرأ حالة الخدمة، وهو الشرط اللي بيربط الإعلان بالخدمة الحقيقية.
     */
    fun setBleHostReady(ready: Boolean) {
        if (bleHostReady == ready) return
        bleHostReady = ready
        reconcile()
    }

    /** جلسة QR مفتوحة = سبب كافٍ إننا نبان. */
    fun setQrOpen(open: Boolean) {
        qrOpen = open
        reconcile()
    }

    /** المقدمة/الخلفية بتغيّر معدل الإعلان والمسح (LOW_LATENCY ↔ BALANCED). */
    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        // الإعلان مش بيتقفل ويفتح تاني: بيتغيّر معدله بس، عشان ما يحصلش فراغ
        // في الظهور كل مرة الشاشة تتقفل.
        runCatching { advertiser?.setForeground(value) }
        if (scanCallback != null) {
            stopScanning()
            startScanning()
        }
    }

    // ------------------------------------------------------------- دورة الحياة

    fun start(context: Context) {
        ctx = context.applicationContext
        foreground = true
        if (running) { reconcile(); return }
        running = true
        note = ""
        // مفيش بلوتوث شغال قبل ما المستخدم يفعّل الـtoggle: المسح والإعلان مع بعض
        reconcile()
        main.postDelayed(tick, TICK_MS)
    }

    fun stop() {
        running = false
        foreground = false
        main.removeCallbacksAndMessages(null)
        stopAdvertising()
        stopScanning()
        ctx = null
        note = ""
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            reconcile()
            main.postDelayed(this, TICK_MS)
        }
    }

    // --------------------------------------------------------------- البوابة

    /**
     * الـtoggle هو المفتاح الوحيد: مقفول = مفيش مسح ومفيش إعلان ومفيش صلاحية شغالة.
     * مفتوح + صلاحية = مسح وإعلان. غير كده الحالة بتقول السبب.
     */
    private fun reconcile() {
        if (!running) return
        val c = ctx ?: return
        if (!enabled(c)) {
            if (scanCallback != null) stopScanning()
            if (advertising) stopAdvertising()
            note = "bleOff"
            return
        }
        if (!hasPermissions(c)) {
            note = "bleNoPerm"
            return
        }
        // كان هنا حاجز «فيه شبكة محلية = mDNS بيكفي» بيقفل الإعلان والمسح على
        // الواي فاي. ده كان غلط: شيت Quick Share الرسمي على سامسونج بيربط جهاز
        // الواي فاي بالإعلان اللي سمعه على البلوتوث، وبيرمي أي جهاز اتشاف على
        // mDNS لوحده من القايمة — فجهازنا ما كانش بيبان في الشيت الرسمي أصلًا.
        // المكتبة نفسها بتوصف الأعراض دي بالحرف في `BleQuickShareAdvertiser`.
        if (scanCallback == null) startScanning()
        // مفيش إعلان قبل ما يكون فيه مستقبل سامع **ومضيف GATT شغال**: الإعلان
        // لوحده بيخلّي الطرف التاني يشوفنا، يدوس، وما يلاقيش حد.
        if (receiverReady && bleHostReady) {
            startAdvertising()
        } else {
            stopAdvertising()
            note = "bleWaiting"
        }
    }

    /** الصلاحيات المطلوبة حسب إصدار أندرويد — الواجهة بتطلبها لما الـtoggle يتفتح. */
    fun neededPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 31) {
        arrayOf(
            android.Manifest.permission.BLUETOOTH_ADVERTISE,
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
        )
    } else {
        arrayOf(
            android.Manifest.permission.BLUETOOTH,
            android.Manifest.permission.BLUETOOTH_ADMIN,
            android.Manifest.permission.ACCESS_FINE_LOCATION,
        )
    }

    private fun hasPermissions(context: Context): Boolean {
        val needed = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                android.Manifest.permission.BLUETOOTH_ADVERTISE,
                android.Manifest.permission.BLUETOOTH_SCAN,
                android.Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(
                android.Manifest.permission.BLUETOOTH,
                android.Manifest.permission.BLUETOOTH_ADMIN,
                android.Manifest.permission.ACCESS_FINE_LOCATION,
            )
        }
        return needed.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun adapter(): BluetoothAdapter? {
        val c = ctx ?: return null
        val mgr = c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return mgr?.adapter
    }

    // -------------------------------------------------------------- الإعلان

    /**
     * يسجّل الإعلان عبر [QuickShareBleAdvertiser]. الإعلان نفسه (الأساسي
     * المختصر + الممتد الظاهر بالاسم) بيتولّد في `:quickshare-p0`، وهنا بس
     * القرار والترتيب مع المسح.
     */
    private fun startAdvertising() {
        if (advertising) return
        val c = ctx ?: return
        val adapter = adapter() ?: run { note = "bleOff"; return }
        if (!adapter.isEnabled) { note = "bleOff"; return }
        if (adapter.bluetoothLeAdvertiser == null) { note = "bleOff"; return }
        val adv = advertiser ?: QuickShareBleAdvertiser(c).also { advertiser = it }
        val started = adv.start(foreground)
        advertising = started
        // المفاتيح المتاحة في الواجهة بس: مفيش نص جديد بيفتح هنا.
        note = if (started) "bleOn" else "bleOff"
    }

    private fun stopAdvertising() {
        runCatching { advertiser?.stop() }
        advertising = false
    }

    // ---------------------------------------------------------------- المسح

    private fun startScanning() {
        if (scanCallback != null) return
        val c = ctx ?: return
        if (!hasPermissions(c)) {
            // مفيش سقوط صامت: السبب بيظهر في الواجهة زي أي حالة تانية
            note = "bleNoPerm"
            return
        }
        val adapter = adapter() ?: return
        if (!adapter.isEnabled) return
        val scanner = adapter.bluetoothLeScanner ?: return
        // فلتر بادئة + قناع على أول ٣ بايت من service data بتاعة النبضة
        val filter = ScanFilter.Builder()
            .setServiceData(
                ParcelUuid(SERVICE_PULSE),
                byteArrayOf(0xFC.toByte(), 0x12, 0x8E.toByte()),
                byteArrayOf(-1, -1, -1),
            )
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(
                if (foreground) ScanSettings.SCAN_MODE_LOW_LATENCY
                else ScanSettings.SCAN_MODE_BALANCED
            )
            .build()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                val data = result?.scanRecord?.getServiceData(ParcelUuid(SERVICE_PULSE)) ?: return
                if (data.size < 3) return
                pulseAt = System.currentTimeMillis()
                note = "blePulse"
                reconcile()
            }

            override fun onScanFailed(errorCode: Int) {
                scanCallback = null
            }
        }
        runCatching { scanner.startScan(listOf(filter), settings, callback) }
        scanCallback = callback
    }

    private fun stopScanning() {
        val callback = scanCallback ?: return
        val scanner = adapter()?.bluetoothLeScanner
        if (scanner != null) runCatching { scanner.stopScan(callback) }
        scanCallback = null
    }

    // ------------------------------------------------- معرّفات ثابتة للجهاز

    /**
     * معرّف الـendpoint: ٤ حروف/أرقام، بيتولّد مرة واحدة ويفضل.
     * mDNS بيعلن نفس المعرّف ده عشان الطرف التاني يربط الإعلانين لجهاز واحد.
     *
     * الحقيقة بقت في [QuickShareIdentity] وحده، لأن مضيف GATT في `:quickshare-p0`
     * محتاج نفس المعرّف. المفاتيح المخزنة زي ما هي (`qsEndpointId`)، فمفيش
     * تثبيت بيفقد هويته.
     */
    fun endpointId(context: Context): ByteArray = QuickShareIdentity.endpointId(context)

    /**
     * نفس الـ١٦ بايت (salt + مفتاح) في البلوتوث وmDNS — هوية واحدة للجهاز.
     * المصدر [QuickShareIdentity]، والمفتاح المخزن زي ما هو (`qsMetadata`).
     */
    fun metadata(context: Context): ByteArray = QuickShareIdentity.metadata(context)
}
