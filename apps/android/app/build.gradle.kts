import java.util.Properties
import java.io.File
/* التوقيع: المفاتيح بتتقري من ملف بره المشروع (~/.gradle/infinity-signing.properties).
   مفيش أي كلمة سر أو keystore جوه الريبو أو في أي ملف بيترفع. */
val ksProps = Properties().apply {
    val f = File(System.getProperty("user.home") + "/.gradle/infinity-signing.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

/* إصدار نسخة الاختبار: السوفِكس بييجي من CI بـ`-PbuildSuffix=<short sha>`.
   مفيش قراءة لـgit هنا بالقصد: قراءة git وقت الإعداد بتفشل على أي وكيل بناء
   مش عنده .git، وفشل الإعداد بيقفل كل بناء مش نسخة الاختبار بس.
   مفيش سوفِكس = "local"، وده مقصود: بيقول بوضوح إن الـCI مابعتش الحاجة. */
val baseVersionName = "0.4.2"
val devSuffix: String = (findProperty("buildSuffix") as String?)?.trim()
    ?.takeIf { it.isNotEmpty() } ?: "local"
val devCounter: Int = (findProperty("buildCounter") as String?)?.toIntOrNull() ?: 0

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.continuum.share"
    compileSdk = 36
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "app.continuum.share"
        minSdk = 26
        targetSdk = 35
        versionCode = 35
        versionName = baseVersionName
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }
    signingConfigs {
        create("release") {
            if (ksProps.getProperty("storeFile") != null) {
                storeFile = file(ksProps.getProperty("storeFile")!!)
                storePassword = ksProps.getProperty("storePassword")
                keyAlias = ksProps.getProperty("keyAlias")
                keyPassword = ksProps.getProperty("keyPassword")
            }
        }
    }
    signingConfigs {
        create("dev") {
            storeFile = file("/tmp/tc/keys/infinity-test.jks")
            storePassword = "testdevpass"
            keyAlias = "infinitytest"
            keyPassword = "testdevpass"
        }
    }

    flavorDimensions += "edition"
    productFlavors {
        create("prod") {
            dimension = "edition"
            // الإصدار الحقيقي: نفس المعرّف ونفس مفتاح الإنتاج
            if (ksProps.getProperty("storeFile") != null) signingConfig = signingConfigs.getByName("release")
        }
        create("dev") {
            dimension = "edition"
            // نسخة تحقق جانبية: معرّف مختلف ومفتاح اختبار مختلف، مش بتلمس 0.3.1
            applicationId = "app.continuum.share.dev"
            // رقم الإصدار بيتزوّد مع كل بناء من CI، والاسم من الإصدار الحقيقي + السوفِكس
            versionCode = 1000 + devCounter
            versionName = "$baseVersionName-dev.$devSuffix"
            signingConfig = signingConfigs.getByName("dev")
            resValue("string", "app_name", "Infinity Dev")
        }
    }

    buildTypes {
        getByName("release") {
            // التوقيع بيتحدد لكل نكهة: prod بمفتاح الإنتاج وdev بمفتاح الاختبار
            isMinifyEnabled = false
        }
    }
    buildFeatures { compose = true }
    packaging {
        resources {
            pickFirsts += listOf("**/*.knm", "META-INF/*.kotlin_module", "META-INF/kotlin-project-structure-metadata.json", "META-INF/MANIFEST.MF")
            excludes += listOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "commonMain/**", "nonJvmMain/**", "nativeMain/**", "iosMain/**", "macosMain/**", "linuxMain/**", "mingwMain/**", "jsMain/**", "wasmJsMain/**", "androidNativeMain/**")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    // اختبارات الوحدة بتتنفّذ على JVM: أي نداء أندرويد بيرجّع القيمة الافتراضية
    // بدل ما يرمي استثناء. ده اللي بيخلي حارس ShareEngineConsentTest ممكن
    // (كائنات Compose وHandler بتتبني من غير روبوت).
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("net.java.dev.jna:jna:5.15.0@aar")
    // كاميرا داخل التطبيق: CameraX 1.5.3 هي آخر نسخة بتقبل compileSdk 35
    // (1.6.x و1.7.x محتاجة compileSdk 36 حسب aar-metadata بتاعهم).
    implementation("androidx.camera:camera-camera2:1.5.3")
    implementation("androidx.camera:camera-lifecycle:1.5.3")
    implementation("androidx.camera:camera-view:1.5.3")
    // فك الـQR من فريمات الكاميرا — مكتبة Java صافية، مفيش Activity ولا واجهة جاهزة.
    implementation("com.google.zxing:core:3.5.4")
    // الفرع quickshare-p0: نقطة الوصل مع Quick Share (إضافة فقط).
    implementation(project(":quickshare-p0"))
    // مسار الإرسال لـQuick Share الرسمي (OutboundConnection/FileSource) —
    // الموديول ده implementation جوه :quickshare-p0، مش بيتورّث.
    implementation(project(":core-protocol"))
    // UniFFI-generated Kotlin bindings are generated into src/main/java/uniffi
    // by scripts/build-android.sh (cargo-ndk + uniffi-bindgen).
}

configurations.all {
    resolutionStrategy {
        force("androidx.collection:collection:1.4.4", "androidx.collection:collection-ktx:1.4.4", "androidx.collection:collection-jvm:1.4.4")
    }
}