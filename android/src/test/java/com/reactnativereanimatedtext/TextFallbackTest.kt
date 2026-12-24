package com.reactnativereanimatedtext

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

// Runs fixtures/text-fallbacks.tsv, shared with the iOS implementation.
class TextFallbackTest {
  /** "<lines>[t][@scale]" or "∅" (no text). */
  private fun layout(value: String): TextLayoutSummary {
    if (value == "∅") return TextLayoutSummary.EMPTY
    val parts = value.split("@")
    val truncated = parts[0].endsWith("t")
    return TextLayoutSummary(
        lineCount = parts[0].removeSuffix("t").toInt(),
        truncated = truncated,
        scale = parts.getOrNull(1)?.toDouble() ?: 1.0)
  }

  @Test
  fun matchesSharedFixtures() {
    val failures = mutableListOf<String>()
    var total = 0
    File("../fixtures/text-fallbacks.tsv").readLines().filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
      val columns = line.split("\t")
      val modeParts = columns[1].split(":")
      val whole =
          TextTransitionFallback.wholeText(
              TextTransitionMode.fromString(modeParts[0]),
              TextTransitionUnit.fromString(modeParts.getOrNull(1)),
              isReveal = columns[0] == "reveal",
              adjustsFontSizeToFit = columns[2] == "1",
              oldLayout = layout(columns[3]),
              newLayout = layout(columns[4]))
      val actual = if (whole) "whole" else "segments"
      total++
      if (actual != columns[5]) failures.add("$line\n  expected: ${columns[5]}\n  actual:   $actual")
    }
    println("Android text fallbacks: ${total - failures.size}/$total fixtures passed")
    assertEquals(failures.joinToString("\n"), 0, failures.size)
  }
}
