plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("com.google.gms.google-services") }
android {
    namespace = "com.sene.ventas"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.sene.ventas"
        minSdk = 23
        targetSdk = 35
        // A13 (auditoría 2026-12-27): la versión empezó en 3.0.0 y sube
        // de 1 en 1 con contador propio de VENTAS (regla del dueño).
        // El código traía 1 / 1.0, que no dice qué copia tiene cada
        // teléfono ni permite actualizar en orden. La página de
        // descarga ya publica 3.0.8, así que esta entrega es el
        // siguiente paso: 3.0.9, sin retroceder. El código numérico
        // se forma con la misma cuenta (mayor*10000 + menor*100 +
        // paso) para que siempre suba: 3.0.9 = 30009, la siguiente 3.0.10 = 30010.
        // Cada entrega a teléfonos sube el último número de 1 en 1.
        versionCode = 30009
        versionName = "3.0.9"
    }
    buildTypes {
        // A10: la APK que se entrega se compila en release, sin
        // depuración. Sin minificar por ahora: es el cambio mínimo y
        // no arriesga romper escáner, impresora ni avisos; lo que se
        // cierra es el acceso a datos privados por depuración USB.
        // La firma sigue siendo la permanente ya configurada en el
        // flujo de compilación; no hay secretos nuevos.
        release {
            isDebuggable = false
            isMinifyEnabled = false
            isShrinkResources = false
        }
        debug {
            isDebuggable = true
        }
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
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.firebase:firebase-messaging:24.1.1")
}
