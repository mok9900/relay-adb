plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
val releaseIdentity = groovy.json.JsonSlurper().parse(rootProject.file("distribution/version.json")) as Map<*, *>
val appBaseId = releaseIdentity["applicationId"].toString()
val releaseCode = releaseIdentity["versionCode"].toString().toInt()
val releaseName = releaseIdentity["versionName"].toString()
val gitRevision = providers.environmentVariable("RELAY_GIT_SHA")
    .orElse(providers.environmentVariable("GITHUB_SHA")).orElse("0".repeat(40)).get()
require(gitRevision.matches(Regex("[0-9a-f]{40}"))) { "Release Git SHA must have 40 lowercase hex digits" }
val relayParallel = providers.gradleProperty("relayParallel").orNull == "true"
val relayLab = providers.gradleProperty("relayLab").orNull == "true"
val relayQaFixtures = providers.gradleProperty("relayQaFixtures").orNull == "true"
require(listOf(relayParallel, relayLab, relayQaFixtures).count { it } <= 1) { "QA fixture provider must not ship in parallel preview" }

android {
    namespace = "kr.dot.relay"
    compileSdk = 35
    defaultConfig {
        applicationId = if (relayLab) "$appBaseId.lab" else if (relayParallel) "$appBaseId.parallel" else appBaseId
        manifestPlaceholders["relayAppLabel"] = if (relayLab) "Relay ADB · Lab" else if (relayParallel) "Relay ADB · 병행 테스트" else "Relay ADB"
        minSdk = 30
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = 35
        versionCode = releaseCode
        versionName = releaseName
        buildConfigField("String", "RELAY_GIT_SHA", "\"$gitRevision\"")
        buildConfigField("String", "RELAY_BUILD_ID", "\"${if (relayLab) "relay-lab" else if (relayParallel) "relay-parallel" else "relay"}-$releaseCode-$gitRevision\"")
        buildConfigField("String", "RELAY_ADB_ENGINE", "\"${releaseIdentity["adbEngine"]}\"")
        buildConfigField("String", "RELAY_RELEASE_CHANNEL", "\"${releaseIdentity["releaseChannel"]}\"")
        @Suppress("UNCHECKED_CAST")
        val included = (releaseIdentity["includedFixIds"] as List<String>).joinToString(",")
        buildConfigField("String", "RELAY_INCLUDED_FIXES", "\"$included\"")
        mapOf(
            "RELAY_RELEASE_SEQUENCE" to "releaseSequence", "RELAY_HOTFIX_ENGINE" to "hotfixEngine",
            "RELAY_CONFIG_SCHEMA" to "configSchema", "RELAY_DB_SCHEMA" to "databaseSchema",
            "RELAY_MIGRATION" to "migration"
        ).forEach { (field, json) -> buildConfigField("int", field, releaseIdentity[json].toString()) }
    }
    sourceSets["main"].java.srcDir(rootProject.file("vendor/libadb-android/java"))
    if (relayQaFixtures) {
        sourceSets["debug"].manifest.srcFile("src/qaFixtures/AndroidManifest.xml")
        sourceSets["debug"].java.srcDir("src/qaFixtures/java")
        sourceSets["androidTest"].java.srcDir("src/qaFixtureTest/java")
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.dex.useLegacyPackaging = true // Compress DEX for the downloadable preview.
    packaging.resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES")
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.github.MuntashirAkon.spake2-java:spake2-android:2.2.1")
    implementation("org.conscrypt:conscrypt-android:2.10.0")
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.android.gms:play-services-auth:22.0.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
