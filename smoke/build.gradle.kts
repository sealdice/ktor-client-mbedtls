plugins { kotlin("multiplatform") }

kotlin {
    androidNativeArm64 { binaries.executable() }
    sourceSets.androidNativeArm64Main.dependencies {
        if (providers.gradleProperty("smokeRepo").isPresent) {
            implementation("${rootProject.group}:${rootProject.name}:${rootProject.version}")
        } else {
            implementation(project(":"))
        }
    }
}
