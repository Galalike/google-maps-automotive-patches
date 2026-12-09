import com.android.build.api.dsl.ApplicationExtension

dependencies {
    testImplementation("junit:junit:4.13.2")
}

configure<ApplicationExtension> {
    namespace = "app.morphe.extension.mapsautomotive.bridge"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
    }

    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
