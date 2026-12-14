package app.continuum.share

import android.content.Context
import kotlin.random.Random
import uniffi.continuum_share_ffi.NodeHandle

/**
 * اسم الإعلان الفريد: `Infinity Share · 4K7`.
 *
 * الاسم ده هو اللي بيتعلن للطرف التاني في **كل** القنوات (mDNS، LocalSend، إعلان
 * النواة، وTXT بتاع Quick Share) — وهو **مقصود إنه مختلف عن اسم الجهاز في إعدادات
 * أندرويد**: قبل كده كان `Infinity 4K7` زي اسم الجهاز بالظبط، فكان بيتلخبط مع
 * Quick Share بتاع النظام في أي قايمة. دلوقتي اسم التطبيق مميز ومقروء.
 *
 * بيتولّد **مرة واحدة** ويتحفظ — مش كل تشغيل — والأبجدية مستبعدة منها الحروف
 * والأرقام اللي بتتلخبط في القراءة: مفيش 0 ولا 1، ومفيش I ولا O ولا L.
 * ٨ × ٢٣ × ٨ = ١٤٧٢ تركيبة.
 *
 * الاسم عرض بس: مفيش أي تغيير في `device_id` ولا `endpoint_id` ولا أي معرّف داخلي.
 * ولو المستخدم سمّى الجهاز بنفسه، الاسم بيتسيب زي ما هو.
 */
object DeviceName {
    private const val PREFIX = "Infinity Share"
    private const val SEPARATOR = " \u00b7 "
    private const val DIGITS = "23456789"
    private const val LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ"

    private val rnd = Random.Default

    /**
     * نمط اسم الإعلان — مصدر واحد للحقيقة. في Wi-Fi Direct بقى **ترتيب عرض بس**
     * (بيتعرض كـ«مرشّح»)، مش شرط اتصال ولا حجب: الهوية بتتأكد بعد الاتصال.
     */
    private val PATTERN = Regex("^$PREFIX$SEPARATOR[$DIGITS][$LETTERS][$DIGITS]$")

    /** النمط القديم `Infinity 4K7` — بنهاجره للجديد بنفس التركيبة. */
    private val LEGACY = Regex("^Infinity ([$DIGITS][$LETTERS][$DIGITS])$")

    /** هل الاسم ده اسم إعلان من تطبيقنا؟ (`Infinity Share · 4K7`) */
    fun isValid(name: String): Boolean = PATTERN.matches(name.trim())

    /** رقم + حرف + رقم: `4K7`. */
    fun suffix(): String = buildString {
        append(DIGITS[rnd.nextInt(DIGITS.length)])
        append(LETTERS[rnd.nextInt(LETTERS.length)])
        append(DIGITS[rnd.nextInt(DIGITS.length)])
    }

    /** الاسم الكامل من تركيبة: `Infinity Share · 4K7`. */
    fun label(suffix: String): String = "$PREFIX$SEPARATOR$suffix"

    /**
     * بيتأكد إن الجهاز له اسم إعلان فريد، ويطبّقه على النواة لو محتاج.
     * آمن للنداء المتكرر: لو الاسم محفوظ صح، مفيش أي تغيير.
     */
    fun ensure(ctx: Context, node: NodeHandle) {
        val stored = Prefs.alias(ctx)
        val live = runCatching { node.alias() }.getOrDefault("")
        val name = normalize(stored) ?: normalize(live) ?: label(suffix())
        if (name != stored) Prefs.setAlias(ctx, name)
        if (live != name) runCatching { node.setAlias(name) }
    }

    /**
     * الاسم المعتمد: الجديد زي ما هو، والقديم (`Infinity 4K7`) بيتحوّل للجديد بنفس
     * التركيبة، وأي اسم كتبه المستخدم بنفسه بيفضل زي ما هو — بما فيها «Infinity».
     *
     * «Infinity» كان بيتستبدل باسم عشوائي لأن الكود كان بيعتبره «اسم افتراضي مش
     * حقيقي». لو المستخدم اختاره بنفسه ده اختياره، وبنحترمه زي أي اسم تاني؛
     * الاسم العشوائي بيتولّد بس لما يكون الحقل فاضي فعلًا.
     */
    private fun normalize(name: String?): String? {
        val value = name?.trim().orEmpty()
        if (value.isEmpty()) return null
        LEGACY.find(value)?.let { return label(it.groupValues[1]) }
        return value
    }
}
