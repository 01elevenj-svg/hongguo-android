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

val appJavaRoot = file("../app/src/main/java")

sourceSets {
    main {
        java {
            setSrcDirs(listOf("src/main/java", appJavaRoot))
            include(
                "android/**/*.java",
                "androidx/**/*.java",
                "com/hongguo/android/BuildConfig.java",
                "com/hongguo/api/**/*.java",
            )
        }
        kotlin {
            setSrcDirs(listOf("src/main/kotlin", appJavaRoot))
            include(
                "com/hongguo/desktop/**/*.kt",
                "com/hongguo/api/**/*.kt",
                "com/hongguo/account/protocol/**/*.kt",
                "com/hongguo/android/comments/**/*.kt",
                "com/hongguo/android/danmaku/DanmakuRepository.kt",
                "com/hongguo/android/danmaku/DanmakuBadge.kt",
                "com/hongguo/android/danmaku/DanmakuEmoji.kt",
            )
        }
    }
    test {
        kotlin.srcDirs("src/test/kotlin")
    }
}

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
