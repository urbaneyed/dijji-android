plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.dijji.messages"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        // dijji-core reaches MessageHost by Class.forName, which R8 cannot
        // see. Without these rules in-app messages vanish from release
        // builds and nothing reports it. See consumer-rules.pro.
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":dijji-core"))
    implementation(libs.core.ktx)
    implementation(libs.appcompat)
    implementation(libs.material)
}
