package com.reactnativereanimatedtext

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

// Runs fixtures/text-change-decisions.tsv, shared with the iOS implementation.
class TextChangeDecisionTest {
  @Test
  fun matchesSharedFixtures() {
    val failures = mutableListOf<String>()
    var total = 0
    File("../fixtures/text-change-decisions.tsv").readLines().filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
      val columns = line.split("\t")
      val key =
          when (columns[1]) {
            "-" -> null
            "changed" -> "b"
            else -> "a"
          }
      val keyAtLastChange = if (columns[1] == "first") null else "a"
      val animates = TextChangeDecision.changeAnimates(TextTransitionMode.fromString(columns[0]), key, keyAtLastChange)
      val state = columns[2]
      val actual =
          TextChangeDecision.decide(
                  animates,
                  isRunning = state != "rest",
                  isWaitingToStart = state == "delay",
                  hasHeldChange = state == "held",
                  isTooSoon = state == "soon" || state == "held")
              .name
              .lowercase()
      total++
      if (actual != columns[3]) failures.add("$line\n  expected: ${columns[3]}\n  actual:   $actual")
    }
    println("Android text change decisions: ${total - failures.size}/$total fixtures passed")
    assertEquals(failures.joinToString("\n"), 0, failures.size)
  }
}
