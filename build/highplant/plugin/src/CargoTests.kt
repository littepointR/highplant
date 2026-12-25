// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionException
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.testframework.TestConsoleProperties
import com.intellij.execution.testframework.sm.FileUrlProvider
import com.intellij.execution.testframework.sm.SMCustomMessagesParsing
import com.intellij.execution.testframework.sm.SMTestRunnerConnectionUtil
import com.intellij.execution.testframework.sm.runner.OutputToGeneralTestEventsConverter
import com.intellij.execution.testframework.sm.runner.SMTRunnerConsoleProperties
import com.intellij.execution.testframework.sm.runner.events.TestFailedEvent
import com.intellij.execution.testframework.sm.runner.events.TestFinishedEvent
import com.intellij.execution.testframework.sm.runner.events.TestIgnoredEvent
import com.intellij.execution.testframework.sm.runner.events.TestStartedEvent
import com.intellij.execution.testframework.sm.runner.events.TestSuiteFinishedEvent
import com.intellij.execution.testframework.sm.runner.events.TestSuiteStartedEvent
import com.intellij.icons.AllIcons
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.io.FileUtil
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

private const val FRAMEWORK = "Cargo"

internal fun cargoTestResult(plan: BuildPlan, handler: ProcessHandler, config: NativeConfiguration): DefaultExecutionResult {
  val properties = CargoTestProperties(config, plan, handler)
  val console = SMTestRunnerConnectionUtil.createAndAttachConsole(FRAMEWORK, handler, properties)
  return DefaultExecutionResult(console, handler).apply { setRestartActions(properties.rerun) }
}

private data class FailedTest(val target: NativeTarget, val name: String)

private class CargoTestProperties(
  config: NativeConfiguration,
  private val plan: BuildPlan,
  private val handler: ProcessHandler,
) : SMTRunnerConsoleProperties(config, FRAMEWORK, DefaultRunExecutor.getRunExecutorInstance()), SMCustomMessagesParsing {
  private val failed = ConcurrentHashMap.newKeySet<FailedTest>()

  override fun getTestLocator() = FileUrlProvider.INSTANCE

  override fun createTestEventsConverter(name: String, properties: TestConsoleProperties): OutputToGeneralTestEventsConverter {
    val targets = project.service<CargoProject>().workspace(plan.root)?.targets.orEmpty()
    return CargoTestOutput(properties, plan, targets) { failed.add(it) }
  }

  val rerun = object : DumbAwareAction(Text.msg("cargo.test.rerun"), null, AllIcons.RunConfigurations.RerunFailedTests) {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = handler.isProcessTerminated && failed.isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
      if (!handler.isProcessTerminated || !TrustedProjects.isProjectTrusted(project)) return
      FileDocumentManager.getInstance().saveAllDocuments()
      val cargo = project.service<CargoProject>()
      try {
        for ((target, cases) in failed.groupBy { it.target }) {
          val options = plan.cargoRun.copy(tests = true, testNames = cases.map { it.name }.sorted(), addedFeatures = emptyList())
          val next = cargo.targetPlan(plan.root, plan.settings, Task.TEST, target, options)
          startTask(project, next, Text.msg("cargo.test.rerun") + " · " + target.name)
        }
      }
      catch (e: ExecutionException) {
        Messages.showErrorDialog(project, e.message ?: Text.msg("cargo.target.stale"), Text.msg("cargo.test.rerun"))
      }
    }
  }
}

private val ansi = Regex("""\u001B\[[0-9;]*m""")
private val running = Regex("""Running (?:unittests )?(.+?\.rs) \(.+\)""")
private val count = Regex("""running (\d+) tests?""")
private val result = Regex("""test (.+?) \.\.\. (ok|FAILED|ignored)(?:, (.*))?""")
private val heading = Regex("""---- (.+) stdout ----""")
private val panic = Regex("""panicked at (.+?\.rs):(\d+):(\d+)""")

private class CargoTestOutput(
  properties: TestConsoleProperties,
  private val plan: BuildPlan,
  private val targets: List<NativeTarget>,
  private val record: (FailedTest) -> Unit,
) : OutputToGeneralTestEventsConverter(FRAMEWORK, properties) {
  private var suite: String? = null
  private var target: NativeTarget? = plan.focus
  private var active = false
  private val failures = linkedMapOf<String, StringBuilder>()
  private var details: StringBuilder? = null

  override fun processConsistentText(text: String, outputType: Key<*>) {
    fireOnUncapturedOutput(text, outputType)
    if (outputType != ProcessOutputTypes.STDOUT) return
    for (line in text.lineSequence()) if (line.isNotEmpty()) accept(line.replace(ansi, "").trim())
  }

  override fun flushBufferOnProcessTermination(exitCode: Int) {
    super.flushBufferOnProcessTermination(exitCode)
    finishSuite()
  }

  private fun path(value: String): Path? = try {
    plan.root.resolve(value).normalize()
  }
  catch (_: InvalidPathException) {
    null
  }

  private fun location(source: Path?, position: String = ""): String? =
    source?.let { "file://" + FileUtil.toSystemIndependentName(it.toString()) + position }

  private fun accept(line: String) {
    val events = processor ?: return
    val file = running.matchEntire(line)?.groupValues?.get(1)
    if (file != null || line.startsWith("Doc-tests ")) {
      finishSuite()
      suite = file ?: line
      target = plan.focus ?: file?.let { source -> targets.singleOrNull { it.source == path(source) } }
      return
    }
    val total = count.matchEntire(line)?.groupValues?.get(1)?.toIntOrNull()
    if (total != null && !active) {
      active = true
      if (suite == null) suite = target?.name ?: FRAMEWORK
      events.onSuiteStarted(TestSuiteStartedEvent(requireNotNull(suite), location(target?.source)))
      events.onTestsCountInSuite(total)
      return
    }
    if (!active) return
    if (line.startsWith("test result: ")) return finishSuite()
    if (line == "failures:") {
      details = null
      return
    }
    val failed = heading.matchEntire(line)?.groupValues?.get(1)
    if (failed != null) {
      details = failures[failed]
      return
    }
    details?.let {
      if (it.length < 65_536) it.appendLine(line)
      return
    }
    val match = result.matchEntire(line) ?: return
    val name = match.groupValues[1].removeSuffix(" - should panic")
    val status = match.groupValues[2]
    if (status == "FAILED") {
      failures[name] = StringBuilder()
      target?.let { record(FailedTest(it, name)) }
      return
    }
    events.onTestStarted(TestStartedEvent(name, location(target?.source)))
    if (status == "ignored") events.onTestIgnored(TestIgnoredEvent(name, match.groupValues[3], null))
    events.onTestFinished(TestFinishedEvent(name, null))
  }

  private fun finishSuite() {
    val events = processor ?: return
    if (active) {
      for ((name, output) in failures) {
        val trace = output.toString()
        val position = panic.find(trace)?.groupValues
        val link = if (position == null) null else location(path(position[1]), ":" + position[2] + ":" + position[3])
        events.onTestStarted(TestStartedEvent(name, link ?: location(target?.source)))
        events.onTestFailure(TestFailedEvent(name, Text.msg("cargo.test.failed", name), trace, false, null, null))
        events.onTestFinished(TestFinishedEvent(name, null))
      }
      events.onSuiteFinished(TestSuiteFinishedEvent(requireNotNull(suite)))
    }
    failures.clear()
    details = null
    active = false
    suite = null
    target = plan.focus
  }
}
