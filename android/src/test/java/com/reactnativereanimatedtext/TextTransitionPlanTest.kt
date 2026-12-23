package com.reactnativereanimatedtext

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

// Runs fixtures/text-transitions.tsv, shared with the iOS implementation.
class TextTransitionPlanTest {
  private fun fromFixture(value: String) = if (value == "∅") "" else value

  /** "=kept -removed +inserted", spaces inside segments as "␠". */
  private fun describeOps(plan: TextTransitionPlan, oldText: String, newText: String): String =
      plan.ops.joinToString(" ") { op ->
        val segment =
            when (op.change) {
              SegmentChange.INSERTED -> newText.substring(op.newRange!!)
              else -> oldText.substring(op.oldRange!!)
            }
        val prefix =
            when (op.change) {
              SegmentChange.KEPT -> "="
              SegmentChange.REMOVED -> "-"
              SegmentChange.INSERTED -> "+"
            }
        prefix + segment.replace(" ", "␠")
      }

  /** staggerIndex of every REMOVED/INSERTED (or KEPT) op in order, "∅" when there is none. */
  private fun describeStagger(plan: TextTransitionPlan, kept: Boolean): String =
      plan.ops.filter { (it.change == SegmentChange.KEPT) == kept }.joinToString(" ") { it.staggerIndex.toString() }.ifEmpty { "∅" }

  @Test
  fun matchesSharedFixtures() {
    val fixtures = File("../fixtures/text-transitions.tsv")
    val failures = mutableListOf<String>()
    var total = 0
    fixtures.readLines().filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
      val columns = line.split("\t")
      val oldText = fromFixture(columns[2])
      val newText = fromFixture(columns[3])
      // Mode column: "mode", "mode:unit" or "mode:unit:scope"; "reveal:mode[:unit]" for a reveal.
      val modeAndUnit = columns[0].split(":")
      val plan =
          if (modeAndUnit[0] == "reveal") {
            TextTransitionPlan.reveal(
                newText,
                TextTransitionMode.fromString(modeAndUnit[1]),
                columns[1],
                TextTransitionUnit.fromString(modeAndUnit.getOrNull(2)))
          } else {
            TextTransitionPlan.plan(
                oldText,
                newText,
                TextTransitionMode.fromString(modeAndUnit[0]),
                columns[1],
                TextTransitionUnit.fromString(modeAndUnit.getOrNull(1)),
                // The JS defaults.
                TextTransitionScope.fromString(
                    modeAndUnit.getOrNull(2) ?: if (modeAndUnit[0] == "roll") "all" else "changed"))
          }
      val direction = if (plan.direction > 0) "up" else "down"
      val ops = describeOps(plan, oldText, newText)
      var stagger = describeStagger(plan, false)
      var expectedStagger = columns.getOrElse(6) { "(missing)" }
      if (columns.size > 7) {
        stagger += " | " + describeStagger(plan, true)
        expectedStagger += " | " + columns[7]
      }
      total++
      if (direction != columns[4] || ops != columns[5] || stagger != expectedStagger) {
        failures.add(
            "${columns[0]}  ${columns[2]} → ${columns[3]}\n" +
                "  expected: ${columns[4]}  ${columns[5]}  [$expectedStagger]\n  actual:   $direction  $ops  [$stagger]")
      }
    }
    println("Android transition plan: ${total - failures.size}/$total fixtures passed")
    assertEquals(failures.joinToString("\n"), 0, failures.size)
  }
}
