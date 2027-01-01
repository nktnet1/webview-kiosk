buildscript {
    repositories { gradlePluginPortal() }
    dependencies { classpath("org.gradle.toolchains:foojay-resolver:1.0.0") }
}

apply<org.gradle.toolchains.foojay.FoojayToolchainsConventionPlugin>()
