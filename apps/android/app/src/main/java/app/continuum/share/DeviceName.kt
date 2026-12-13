package app.continuum.share

import android.content.Context
import kotlin.random.Random
import uniffi.continuum_share_ffi.NodeHandle

/**
 * اسم الجهاز الفريد: `Infinity 4K7`.
 *
 * كل الأجهزة كانت اسمها «Infinity» فمستحيل تفرّق بينهم في القايمة. الاسم هنا
 * بيتولّد **مرة واحدة** ويتحفظ — مش كل تشغيل — والأبجدية مستبعدة منها الحروف
 * والأرقام اللي بتتلخبط في القراءة: مفيش 0 ولا 1، ومفيش I ولا O ولا L.
 * ٨ × ٢٣ × ٨ = ١٤٧٢ تركيبة.
 *
 * الاسم عرض بس: مفيش أي تغيير في `device_id` ولا `endpoint_id` ولا أي معرّف داخلي.
 * ولو المستخدم سمّى الجهاز بنفسه، الاسم بيتسيب زي ما هو.
 */
object DeviceName {
    private const val PREFIX = "Infinity"
    private const val DIGITS = "23456789"
    private const val LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ"

    private val rnd = Random.Default

    /**
     * نمط اسم الجهاز — مصدر واحد للحقيقة. في Wi-Fi Direct بقى **ترتيب عرض بس**
     * (بيتعرض كـ«مرشّح»)، مش شرط اتصال ولا حجب: الهوية بتتأكد بعد الاتصال.
     */
    private val PATTERN = Regex("^$PREFIX [$DIGITS][$LETTERS][$DIGITS]$")

    /** هل الاسم ده اسم جهاز من تطبيقنا؟ (`Infinity 4K7`) */
    fun isValid(name: String): Boolean = PATTERN.matches(name.trim())

    /** رقم + حرف + رقم: `4K7`. */
    fun suffix(): String = buildString {
        append(DIGITS[rnd.nextInt(DIGITS.length)])
        append(LETTERS[rnd.nextInt(LETTERS.length)])
        append(DIGITS[rnd.nextInt(DIGITS.length)])
    }

    /**
     * بيتأكد إن الجهاز له اسم فريد، ويطبّقه على النواة لو محتاج.
     * آمن للنداء المتكرر: لو الاسم محفوظ صح، مفيش أي تغيير.
     */
    fun ensure(ctx: Context, node: NodeHandle) {
        val stored = Prefs.alias(ctx)
        val live = runCatching { node.alias() }.getOrDefault("")
        val name = when {
            // المستخدم سمّاه بنفسه: نسيبه
            stored != null && stored.isNotBlank() && stored != PREFIX -> stored
            // الاسم الافتراضي القديم (أو مفيش اسم): نضيف التركيبة مرة واحدة
            stored.isNullOrBlank() && live.isNotBlank() && live != PREFIX -> {
                // اسم مخصص موجود في النواة بس مش في التفضيلات: نتبنّاه زي ما هو
                Prefs.setAlias(ctx, live)
                return
            }
            else -> "$PREFIX ${suffix()}"
        }
        if (name != stored) Prefs.setAlias(ctx, name)
        if (live != name) runCatching { node.setAlias(name) }
    }
}
