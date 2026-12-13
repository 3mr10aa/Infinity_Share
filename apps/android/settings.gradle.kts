pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "continuum-share"
include(":app")
// الفرع quickshare-p0: موديولات Quick Share المنقولة من Bada + نقطة الوصل.
include(":core-protocol")
include(":core-protocol-test")
include(":discovery-android")
include(":service-android")
include(":quickshare-p0")
