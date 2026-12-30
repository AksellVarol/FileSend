package com.aksell.filesend

/**
 * Dependency-free checks for the pure logic (no JUnit, framework-only project).
 * Run manually with kotlinc + org.json on the classpath, or port to JUnit later:
 *   kotlinc Format.kt History.kt FormatTest.kt -include-runtime -d test.jar && java -jar test.jar
 * (History.kt needs android.content.Context + org.json stubs for that route;
 * the Format checks below need only Format.kt.)
 */
fun main() {
    fun check(cond: Boolean, label: String) {
        if (!cond) throw AssertionError("FAILED: $label")
        println("ok: $label")
    }

    check(Format.fa("12") == "۱۲", "fa digits")
    check(Format.faSize(700L * 1024 * 1024).contains("مگابایت"), "faSize MB")
    check(Format.typeIcon("clip.MP4") == "🎬", "icon mp4")
    check(Format.typeIcon("a.zip") == "📦", "icon zip")
    check(Format.typeIcon("noext") == "📄", "icon default")

    val now = 1_700_000_000_000L
    val h = 3600_000L
    check(
        Format.expiryBadge("active", now + 11 * h, now) ==
            Format.Badge(Format.BadgeKind.GREEN, "۱۱ ساعت مانده"),
        "badge green 11h"
    )
    check(
        Format.expiryBadge("active", now + 30 * 60_000L, now).kind == Format.BadgeKind.ORANGE,
        "badge orange <1h"
    )
    check(
        Format.expiryBadge("active", now - 1, now) ==
            Format.Badge(Format.BadgeKind.RED, "منقضی شده"),
        "badge red expired"
    )
    check(
        Format.expiryBadge("deleted", now + 5 * h, now) ==
            Format.Badge(Format.BadgeKind.GRAY, "حذف شده"),
        "badge gray deleted"
    )
    check(Format.isExpired("active", now - 1, now), "isExpired true")
    check(!Format.isExpired("deleted", now - 1, now), "isExpired deleted false")
    check(Format.dayTime(now, now).startsWith("امروز"), "dayTime today")

    println("ALL CHECKS PASSED")
}
