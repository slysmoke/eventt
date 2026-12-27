plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

group = "org.eventt"
version = "1.0.0"

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:database"))
    implementation(project(":core:nostr"))
    implementation(project(":core:esi"))
    implementation(project(":ui:theme"))
    implementation(project(":ui:common"))
    implementation(libs.okhttp.core)
    implementation(compose.desktop.currentOs)
    implementation(libs.compose.material3)
    implementation(libs.compose.components.resources)
    // Only its Basic* (foundation) composables are used; keep our material3 instead of its alpha.
    implementation(libs.richeditor) { exclude(group = "org.jetbrains.compose.material3") }
    testImplementation(libs.quartz.jvm) // keys for the chat render test
    testImplementation(libs.compose.ui.test) // headless render test of the leaderboard
}
