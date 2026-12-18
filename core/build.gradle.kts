plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)
    sourceSets.test { kotlin.srcDir("../test-fixtures/kotlin") }
}
// Pre-existing fake transports do not model the sync-encryption state route; the feature's own tests enforce discovery explicitly (EncryptedWorkspaceGuard.enforceDiscovery).
tasks.withType<Test>().configureEach { systemProperty("ambulando.wsenc.skipDiscovery", "true") }
java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }

dependencies {
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(libs.okhttp)
    implementation(libs.bouncycastle)
    api(libs.secp256k1.kmp)
    api(libs.androidx.sqlite)
    api(libs.androidx.sqlite.bundled)
    testImplementation(libs.secp256k1.jni.jvm)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}
