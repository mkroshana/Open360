// Top-level build file where you can add configuration options common to all sub-projects/modules.
buildscript {
    dependencies {
        constraints {
            // AGP 9.6 brings in 33.7.2 itself: this constraint and lint's in each module can go then
            classpath(libs.guava) {
                because("the Android plugin brings in 33.4.0, which has a known flaw (GHSA-xxph-c9ww-hj94)")
            }
        }
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
