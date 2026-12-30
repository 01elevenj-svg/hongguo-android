plugins {
    kotlin("jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(17)
}

application {
    applicationName = "HongguoDesktop"
    mainClass.set("com.hongguo.desktop.DesktopMainKt")
}

val syncSharedCore by tasks.registering(Sync::class) {
    from(file("../app/src/main/java")) {
        include(
            "com/hongguo/api/**/*.java",
            "com/hongguo/api/**/*.kt",
            "com/hongguo/account/protocol/**/*.kt",
            "com/hongguo/android/comments/**/*.kt",
            "com/hongguo/android/danmaku/DanmakuRepository.kt",
            "com/hongguo/android/danmaku/DanmakuBadge.kt",
            "com/hongguo/android/danmaku/DanmakuEmoji.kt",
        )
    }
    into(layout.buildDirectory.dir("generated-core-src"))
}

sourceSets {
    main {
        java.srcDirs("src/main/java", syncSharedCore)
        kotlin.srcDirs("src/main/kotlin", syncSharedCore)
    }
    test {
        kotlin.srcDirs("src/test/kotlin")
    }
}

tasks.named("compileKotlin") { dependsOn(syncSharedCore) }
tasks.named("compileJava") { dependsOn(syncSharedCore) }

tasks.named<ProcessResources>("processResources") {
    from(file("../app/src/main/assets")) {
        include("upstream.json")
    }
    from(file("../docs/images")) {
        include("logo.png")
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.json:json:20240303")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")

    testImplementation("junit:junit:4.13.2")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}
