# Quick Share P0 — فرع `quickshare-p0`

- **الفرع**: `quickshare-p0` من `c5c229f04cf09d57a1ceeb09a9779b8465700f58`.
- **المصدر**: [kyujin-cho/Bada](https://github.com/kyujin-cho/Bada) عند الكوميت `8f92b7a2a85ee5747a114ed12bef3ac1cd57bdc3` (2026-12-07)، ترخيص GPL-3.0-or-later.
- **النوع**: إضافة فقط. مفيش سطر من كود Infinity القديم اتعدل أو اتمسح.
- **الحالة**: الترجمة نجحت على 98 (٧٥ مهمة، صفر أخطاء) عند `c19cf6b`. مفيش تشغيل على جهاز لحد الآن.
- **الترخيص**: الريبو كله GPL-3.0-or-later من الفرع ده (شوف `LICENSE` و`NOTICE.md`).

## إيه اللي اتضاف

| المسار | إيه ده |
|---|---|
| `apps/android/core-protocol/` | بروتوكول Quick Share (Kotlin/JVM خالص) — منقول حرفيًا من Bada |
| `apps/android/core-protocol-test/` | فيكستشرات وKAT vectors — منقول حرفيًا (لازم لأن `core-protocol` بيعتمد عليه في الاختبارات) |
| `apps/android/discovery-android/` | اكتشاف mDNS عبر NsdManager + BLE + Wi-Fi Direct — منقول حرفيًا |
| `apps/android/service-android/` | خدمة الاستقبال والـMediaStore والإشعارات بتاعة Bada — منقول حرفيًا |
| `apps/android/quickshare-p0/` | **جديد**: نقطة الوصل الوحيدة |
| `apps/android/gradle/libs.versions.toml` | **جديد**: كتالوج الإصدارات اللي الموديولات المنقولة بتقرأ منه |
| `QUICKSHARE-P0.md` | الملف ده |

### ملفات المشروع القائم اللي اتلمست (ملفات بناء فقط)

1. `apps/android/settings.gradle.kts` — إضافة `include` للموديولات الخمسة.
2. `apps/android/build.gradle.kts` — الإضافات: `android.library`, `kotlin.jvm`, `protobuf`، والنسخ بقت من الكتالوج (Kotlin 2.1.0).
3. `apps/android/gradle.properties` — إضافة `android.suppressUnsupportedCompileSdk=36`.
4. `apps/android/app/build.gradle.kts` — `compileSdk 35 → 36` + `implementation(project(":quickshare-p0"))`.

مفيش أي ملف Kotlin/Rust/XML من كود Infinity القديم اتلمس. `AndroidManifest.xml` بتاع `:app` زي ما هو — كل الصلاحيات والخدمات الجديدة بتتضاف من manifest موديول `:quickshare-p0`.

## إزاي بيشتغل

1. مفتاح **«استقبال Quick Share (تجريبي)»** في إعدادات Infinity → قسم «استلام». **مقفول افتراضيًا**.
   لما يتفتح بيبدأ الخدمة، ولما يتقفل بيوقفها. و`QuickShareBootProvider` (ContentProvider) بيتعمل له إنشاء مع بدء العملية، بس بيقرا المفتاح الأول — لو مقفول مش بيشغّل حاجة.
   **نافذة زمنية**: المفتاح بيقفل لوحده بعد **15 دقيقة** (`QuickSharePrefs.RECEIVE_WINDOW_MINUTES`)، الخدمة بتقف والإشعار بيختفي. الوقت متسجل في التفضيلات، فلو العملية اتقتلت ورجعت بعد النافذة الخدمة مش هتشتغل.
2. `QuickShareInboxService` بيفتح foreground service بنوع `connectedDevice` وبإشعار خاص بيه.
3. بيفتح `TcpReceiverServer` (من `core-protocol`) على منفذ عابر، ويعلن نفسه عبر `Discovery.advertise()` باسم الجهاز = `Prefs.alias` بتاع Infinity مقصوص على 19 بايت UTF-8.
4. كل ملف بيوصل بيتكتب في `<inbox>/.quickshare-<id>-<name>.part` عبر `InboxDestinationFactory`، وعند آخر chunk بيتعمل rename لاسم نهائي في نفس مجلد الـinbox — فالملف يظهر في لستة Infinity الحالية من غير أي تعديل في كودها.
5. **موافقة صريحة لكل استقبال** (fail-closed): لما يجي طلب، بيطلع إشعار عالي الأهمية فيه اسم الجهاز المرسل واسم الملف وحجمه، وزرارين **«قبول»** و**«رفض»**. لو المستخدم ما ردّش خلال **60 ثانية** (`QuickShareInboxService.CONSENT_TIMEOUT_MS`) الطلب بيترفض. لو المفتاح اتقفل أثناء الانتظار، كل الطلبات المعلّقة بتترفض.
   الإشعار الثابت فيه كمان زرار **«إيقاف»** بيقفل المفتاح ويوقف الخدمة فورًا.

## التجربة

1. موبايل فيه التطبيق + موبايل تاني عليه Quick Share، الاتنين على نفس الواي فاي (من غير عزل عملاء).
2. من إعدادات Infinity → «استلام»: افتح مفتاح **«استقبال Quick Share (تجريبي)»**، واقبل صلاحيات "الأجهزة القريبة" لو ظهرت.
3. من الموبايل التاني: شارك صورة → Quick Share → المفروض يظهر جهاز اسمه نفس alias بتاع Infinity.
4. ابعت من الموبايل التاني.
5. المتوقع على موبايل Infinity: **إشعار** «طلب استقبال من <اسم الجهاز>» وفيه اسم الملف وحجمه وزرارين قبول/رفض.
   - **قبول** → الملف بيتنزّل ويظهر في inbox.
   - **رفض** → المرسل بيشوف الرفض، مفيش ملف.
   - **مفيش رد لـ60 ثانية** → رفض تلقائي (نفس نتيجة الرفض).
6. جرّب كمان: اقفل مفتاح الاستقبال وانت لسه شايف الإشعار → الطلب بيترفض والإشعار بيفضل على الشاشة؟ لأ، بيتشال مع إيقاف الخدمة.
7. اللوجز: `adb logcat -s QuickShareP0`.

## نقاط التكرار — الحالة في P0 والمطلوب في الدمج النهائي

| # | الحاجة | الحالة في P0 | المطلوب في الدمج النهائي |
|---|---|---|---|
| 1 | اكتشاف الأجهزة | **مكرر**: Infinity عنده اكتشاف واي فاي (multicast + mDNS + probes)، وBada بيجيب تاني عبر NsdManager/BLE/Wi-Fi Direct | اكتشاف واحد. على الأقل: مصدر واحد للأجهزة في الواجهة، ومحاولة توحيد طبقة mDNS |
| 2 | الاستقبال | **مكرر (مقبول)**: بروتوكول Infinity + بوابة المتصفح، وBada مستقبل TCP تاني | مسار استقبال واحد واضح للمستخدم، والباقي خلف إعداد |
| 3 | خدمة الخلفية | **مكرر**: `TransferService` (dataSync) + `QuickShareInboxService` (connectedDevice) = إشعارين | خدمة واحدة بنوعين `dataSync|connectedDevice` وإشعار واحد |
| 4 | لستة الأجهزة | **مكرر**: لستة Infinity ولستة Quick Share منفصلتين، ونفس الجهاز ممكن يظهر مرتين | لستة واحدة، مع وسم لمصدر الاكتشاف |
| 5 | الاقتران | **منفصلين**: كود 6 أرقام عند Infinity، PIN 4 أرقام عند Quick Share | تجربة واحدة مفهومة للمستخدم (مش بالضرورة نفس البروتوكول) |
| 6 | اسم الجهاز | **منفصلين** نظريًا، لكن P0 بيقرأ `Prefs.alias` ويقصه 19 بايت | مصدر واحد للاسم: `Prefs.alias` فقط، مقصوص 19 بايت UTF-8 |
| 7 | مكان الحفظ | **واحد**: inbox بتاع Infinity (Bada's Downloads مش مستخدم في P0) | يفضل inbox، مع خيار "احفظ في Downloads" لو المستخدم عايز |
| 8 | الإرسال | **مش داخل في P0** | قرار وقتها: `OutboundConnection` من Bada أو مسار Infinity، واحد بس |

قاعدة P0: التكرار الموجود مقبول مؤقتًا، وأي تكرار جديد مش لازم ممنوع.

## متوقع يفشل في البناء (لـ98)

مفيش بناء اتعمل هنا (مفيش Android SDK ولا JDK toolchain في بيئتي). دول أكتر النقاط المرشحة للمشاكل:

1. **AGP 8.7.3 + compileSdk 36**: محتاج `android.suppressUnsupportedCompileSdk=36` (متضاف). لو لسه بيرفض، الحل رفع AGP لـ8.9+ (تغيير أكبر، يستاهل قرار).
2. **JDK toolchain 17** للموديولين JVM (`core-protocol`, `core-protocol-test`): لو الـJDK 17 مش متاح كـtoolchain، Gradle هيفشل بـ"No matching toolchains". الحل: `org.gradle.java.installations.paths` أو تشغيل Gradle على JDK 17.
3. **Kotlin 2.1.0 + Compose**: `org.jetbrains.kotlin.plugin.compose` اترفع مع Kotlin من نفس الكتالوج. لو ظهر خطأ توافق مع Compose BOM 2024.12.01، الحل رفع الـBOM.
4. **protobuf**: بلوجن `com.google.protobuf:0.9.5` بينزّل `protoc 4.28.3` من Maven وقت البناء (محتاج نت).
5. **minSdk**: الموديولات المنقولة بقت بتقرأ `minSdk=26` من الكتالوج بدل 24 بتاع Bada. ده مقصود (يطابق التطبيق) ومش تعديل في كودها.
6. **`explicitApi()` + `allWarningsAsErrors`** في `core-protocol`: بيطبقوا على كود Bada نفسه، مش على كودنا.
7. **تشغيل الخدمة من الـprovider**: على أندرويد 12+ لو العملية بدأت في الخلفية، `startForegroundService` هيرمي استثناء — متلقط ومتسجل، مش كراش.
8. **الترخيص اتحل** (كوميت `7cd3166`): `LICENSE` = GPL-3.0، و`NOTICE.md` فيه مصدر Bada والكوميت والـprotos بـApache-2.0 وسطر العلامات التجارية، و`Cargo.toml` بقى `GPL-3.0-or-later`.

## اللي بعده (P1)

شاشة موافقة + PIN بتصميم Infinity، إشعارات حقيقية، مفتاح تشغيل/إيقاف، مكان الحفظ، ودمج الخدمتين في خدمة واحدة.
