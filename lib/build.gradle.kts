import com.vanniktech.maven.publish.AndroidSingleVariantLibrary

plugins {
  alias(libs.plugins.android.library)
  alias(libs.plugins.kotlin.android)
  alias(libs.plugins.mavenPublish)
}

android {
  namespace = "com.sd.lib.downloader"
  compileSdk = libs.versions.androidCompileSdk.get().toInt()
  defaultConfig {
    minSdk = 21
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
  }

  kotlinOptions {
    jvmTarget = "1.8"
    moduleName = "com.sd.lib.downloader"
  }

  testOptions {
    unitTests.isReturnDefaultValues = true
  }
}

dependencies {
  compileOnly(libs.kotlin.coroutines)
  testImplementation(libs.junit)
  testImplementation(libs.kotlin.coroutines)
  testImplementation(libs.kotlin.coroutines.test)
}

mavenPublishing {
  configure(
    AndroidSingleVariantLibrary(
      variant = "release",
      sourcesJar = true,
      publishJavadocJar = true,
    )
  )
}