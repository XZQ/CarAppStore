plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

fun configValue(name: String): String =
    (providers.gradleProperty(name).orNull ?: providers.environmentVariable(name).orNull).orEmpty()

fun buildConfigString(name: String): String {
    val escaped = configValue(name)
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\r", "\\r")
        .replace("\n", "\\n")
    return "\"$escaped\""
}

android {
    namespace = "com.xzq.appstore.data"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        buildConfigField("String", "CARAPPSTORE_CATALOG_DEV_URL", buildConfigString("CARAPPSTORE_CATALOG_DEV_URL"))
        buildConfigField("String", "CARAPPSTORE_CATALOG_TEST_URL", buildConfigString("CARAPPSTORE_CATALOG_TEST_URL"))
        buildConfigField("String", "CARAPPSTORE_CATALOG_PROD_URL", buildConfigString("CARAPPSTORE_CATALOG_PROD_URL"))
        buildConfigField("String", "CARAPPSTORE_DOWNLOAD_DEV_BASE_URL", buildConfigString("CARAPPSTORE_DOWNLOAD_DEV_BASE_URL"))
        buildConfigField("String", "CARAPPSTORE_DOWNLOAD_TEST_BASE_URL", buildConfigString("CARAPPSTORE_DOWNLOAD_TEST_BASE_URL"))
        buildConfigField("String", "CARAPPSTORE_DOWNLOAD_PROD_BASE_URL", buildConfigString("CARAPPSTORE_DOWNLOAD_PROD_BASE_URL"))
        buildConfigField("String", "CARAPPSTORE_CATALOG_AUTH_MODE", buildConfigString("CARAPPSTORE_CATALOG_AUTH_MODE"))
        buildConfigField("String", "CARAPPSTORE_DOWNLOAD_AUTH_MODE", buildConfigString("CARAPPSTORE_DOWNLOAD_AUTH_MODE"))
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlinOptions {
        jvmTarget = "21"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation(project(":common"))
    implementation(project(":core"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit4)
    testImplementation(libs.org.json)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
}
