package app.continuum.share

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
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
import java.security.SecureRandom
import java.util.UUID

/**
 * إعلان ومسح Quick Share على BLE — النسخة التجريبية الأولى.
 *
 * الاتجاهين مختلفين ومش نفس الـUUID:
 *  - **الإعلان** (`0xFEF3`): إطار ٢٧ بايت بيخلّي الجهاز يبان في شيت المشاركة عند
 *    الطرف التاني (سامسونج بيرمي أي جهاز mDNS مالوش إعلان BLE على الـUUID ده).
 *    الإطار أطول من ٣١ بايت لو دخل في الـadvertisement الأساسي، فبيتحط في
 *    **scan response** والـadvertisement الأساسي فيه الـUUID بس.
 *  - **المسح** (`0xFE2C`): نبضة المُرسِل اللي بتوقّظنا، بنفلترها ببادئة ٣ بايت
 *    `fc 12 8e` على الـservice data (٢٣ بايت).
 *
 * مفيش بث دايم: بنعلن بس لو المستخدم فعّل «ظاهر دايمًا»، أو فيه جلسة QR مفتوحة،
 * أو شفنا نبضة خلال آخر ٣٠ ثانية. غير كده بنسكت.
 *
 * كل حاجة هنا اختيارية ومقفولة افتراضيًا: لو مفيش صلاحية أو مفيش بلوتوث، بنكتب
 * الحالة وبنسيب المسار الشغال زي ما هو.
 */
object QuickShareBle {
    /** حالة مختصرة للواجهة: "bleOn" / "blePulse" / "bleOff" / فاضي. */
    var note by mutableStateOf("")
        private set

    private val SERVICE_ADVERTISE: UUID = UUID.fromString("0000fef3-0000-1000-8000-00805f9b34fb")
    private val SERVICE_PULSE: UUID = UUID.fromString("0000fe2c-0000-1000-8000-00805f9b34fb")

    // إطار الإعلان: 0x4a | body_len | 0x23 | endpoint_id(4) | info_len | EndpointInfo | token(2)
    private const val FRAME_TYPE = 0x4A
    private const val VERS_PCP = 0x23
    private const val ENDPOINT_ID_LEN = 4
    private const val ENDPOINT_INFO_LEN = 17      // header(1) + metadata(16)، الاسم مخفي
    private const val BODY_LEN = 1 + ENDPOINT_ID_LEN + 1 + ENDPOINT_INFO_LEN   // 23
    private const val FRAME_LEN = 2 + BODY_LEN + 2                            // 27
    private const val HEADER_HIDDEN_PHONE = 0x32  // version=1 | hidden | PHONE(1)

    private const val WINDOW_MS = 30_000L          // نافذة الخمول بعد آخر نبضة
    private const val TICK_MS = 5_000L

    private val ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray()
    private val main = Handler(Looper.getMainLooper())
    private val random = SecureRandom()

    private var ctx: Context? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var scanCallback: ScanCallback? = null
    private var advertising = false
    private var foreground = true
    private var qrOpen = false

    /** المحرك بيقول إمتى منفذ المستقبل بقى سامع فعلًا. */
    @Volatile
    private var receiverReady = false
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

    /** جلسة QR مفتوحة = سبب كافٍ إننا نبان. */
    fun setQrOpen(open: Boolean) {
        qrOpen = open
        reconcile()
    }

    /** المقدمة/الخلفية بتغيّر وضع الإعلان والمسح (LOW_LATENCY ↔ BALANCED). */
    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        if (advertising) {
            stopAdvertising()
            reconcile()
        }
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
        if (scanCallback == null) startScanning()
        // مفيش إعلان قبل ما يكون فيه مستقبل سامع فعلًا: الإعلان لوحده بيخلّي
        // الطرف التاني يشوفنا، يدوس، وما يلاقيش حد. المحرك بيقول لنا إمتى.
        if (receiverReady) startAdvertising() else stopAdvertising()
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

    private fun startAdvertising() {
        if (advertising) return
        val adapter = adapter() ?: run { note = "bleOff"; return }
        if (!adapter.isEnabled) { note = "bleOff"; return }
        val le = adapter.bluetoothLeAdvertiser ?: run { note = "bleOff"; return }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(
                if (foreground) AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
                else AdvertiseSettings.ADVERTISE_MODE_BALANCED
            )
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()
        // الأساسي: الـUUID بس. الإطار (٢٧ بايت) في الـscan response عشان يفضل
        // جوه حد ٣١ بايت القديم.
        val primary = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE_ADVERTISE))
            .setIncludeDeviceName(false)
            .build()
        val response = AdvertiseData.Builder()
            .addServiceData(ParcelUuid(SERVICE_ADVERTISE), buildFrame())
            .setIncludeDeviceName(false)
            .build()

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                advertising = true
                note = "bleOn"
            }

            override fun onStartFailure(errorCode: Int) {
                advertising = false
                note = "bleOff"
            }
        }
        runCatching { le.startAdvertising(settings, primary, response, callback) }
        advertiseCallback = callback
    }

    private fun stopAdvertising() {
        val le = adapter()?.bluetoothLeAdvertiser
        val callback = advertiseCallback
        if (le != null && callback != null) runCatching { le.stopAdvertising(callback) }
        advertiseCallback = null
        advertising = false
    }

    /** إطار الإعلان بالبايت بالظبط زي ما بيوصله الطرف التاني. */
    private fun buildFrame(): ByteArray {
        val out = ByteArray(FRAME_LEN)
        out[0] = FRAME_TYPE.toByte()
        out[1] = BODY_LEN.toByte()
        out[2] = VERS_PCP.toByte()
        endpointId().copyInto(out, 3)
        out[7] = ENDPOINT_INFO_LEN.toByte()
        out[8] = HEADER_HIDDEN_PHONE.toByte()
        metadata().copyInto(out, 9)          // 16 بايت: salt + مفتاح
        deviceToken().copyInto(out, 25)
        return out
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
     */
    fun endpointId(context: Context): ByteArray {
        val stored = prefs(context).getString("qsEndpointId", null)
        if (stored != null && stored.length == ENDPOINT_ID_LEN) {
            return stored.toByteArray(Charsets.US_ASCII)
        }
        val id = String(CharArray(ENDPOINT_ID_LEN) { ALNUM[random.nextInt(ALNUM.size)] })
        prefs(context).edit().putString("qsEndpointId", id).apply()
        return id.toByteArray(Charsets.US_ASCII)
    }

    private fun endpointId(): ByteArray {
        val c = ctx ?: return String(CharArray(ENDPOINT_ID_LEN) { ALNUM[random.nextInt(ALNUM.size)] })
            .toByteArray(Charsets.US_ASCII)
        return endpointId(c)
    }

    /** نفس الـ١٦ بايت (salt + مفتاح) في البلوتوث وmDNS — هوية واحدة للجهاز. */
    fun metadata(context: Context): ByteArray {
        val stored = prefs(context).getString("qsMetadata", null)
        if (stored != null && stored.length == 32) {
            return ByteArray(16) { stored.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        prefs(context).edit().putString("qsMetadata", hexOf(bytes)).apply()
        return bytes
    }

    private fun metadata(): ByteArray {
        val c = ctx ?: return ByteArray(16).also { random.nextBytes(it) }
        return metadata(c)
    }

    private fun hexOf(bytes: ByteArray) =
        bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun deviceToken(): ByteArray {
        val c = ctx
        val stored = c?.let { prefs(it).getString("qsToken", null) }
        if (stored != null && stored.length == 4) {
            return ByteArray(2) { stored.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
        val bytes = ByteArray(2).also { random.nextBytes(it) }
        c?.let {
            val hex = hexOf(bytes)
            prefs(it).edit().putString("qsToken", hex).apply()
        }
        return bytes
    }
}
