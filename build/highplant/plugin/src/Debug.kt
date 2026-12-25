// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XExpression
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.breakpoints.XBreakpointHandler
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import com.intellij.xdebugger.evaluation.EvaluationMode
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider
import com.intellij.xdebugger.frame.XSuspendContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments
import org.eclipse.lsp4j.debug.ContinueArguments
import org.eclipse.lsp4j.debug.DisconnectArguments
import org.eclipse.lsp4j.debug.ExitedEventArguments
import org.eclipse.lsp4j.debug.InitializeRequestArguments
import org.eclipse.lsp4j.debug.NextArguments
import org.eclipse.lsp4j.debug.OutputEventArguments
import org.eclipse.lsp4j.debug.PauseArguments
import org.eclipse.lsp4j.debug.SetBreakpointsArguments
import org.eclipse.lsp4j.debug.Source
import org.eclipse.lsp4j.debug.SourceBreakpoint
import org.eclipse.lsp4j.debug.StackTraceArguments
import org.eclipse.lsp4j.debug.StepInArguments
import org.eclipse.lsp4j.debug.StepOutArguments
import org.eclipse.lsp4j.debug.StoppedEventArguments
import org.eclipse.lsp4j.debug.TerminatedEventArguments
import org.eclipse.lsp4j.debug.launch.DSPLauncher
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer

class NativeBreakpoint : XLineBreakpointType<XBreakpointProperties<*>>("highplant-line", Text.msg("debug.breakpoint")) {
  override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean =
    file.isInLocalFileSystem && language(file) != null

  override fun createBreakpointProperties(file: VirtualFile, line: Int): XBreakpointProperties<*>? = null
}

internal fun startDebug(project: Project, root: Path, program: Program, args: List<String>, remote: String): XDebugSession {
  val starter = object : XDebugProcessStarter() {
    override fun start(session: XDebugSession): XDebugProcess = NativeDebug(session, root, program, args, remote)
  }
  return XDebuggerManager.getInstance(project).newSessionBuilder(starter)
    .sessionName(Text.msg("debug.title") + " · " + program.name).showTab(true).startSession().session
}

private typealias LineBreakpoint = XLineBreakpoint<XBreakpointProperties<*>>

private class DebugHandler(private val input: () -> OutputStream?, private val close: () -> Unit) : ProcessHandler() {
  override fun destroyProcessImpl() = close()
  override fun detachProcessImpl() = close()
  override fun detachIsDefault(): Boolean = false
  override fun getProcessInput(): OutputStream? = input()
  fun finish(code: Int) = notifyProcessTerminated(code)
}

private class NativeDebug(
  session: XDebugSession,
  private val root: Path,
  private val program: Program,
  private val args: List<String>,
  private val remote: String,
) : XDebugProcess(session), IDebugProtocolClient {
  private val pool = AppExecutorUtil.createBoundedApplicationPoolExecutor("Highplant LLDB", 5)
  private val handler = DebugHandler({ adapter?.outputStream }) { stop() }
  private val closed = AtomicBoolean()
  private val ending = AtomicBoolean()
  private val pause = AtomicReference<DebugPause?>()
  private val points = ConcurrentHashMap<LineBreakpoint, XSourcePosition>()
  @Volatile private var adapter: Process? = null
  @Volatile private var listener: ServerSocket? = null
  @Volatile private var channel: Socket? = null
  @Volatile private var server: IDebugProtocolServer? = null
  @Volatile private var configured = false
  @Volatile private var activeThread = 0
  @Volatile private var exitCode = 0
  @Volatile private var temporary: XSourcePosition? = null

  private val breakpoints = object : XBreakpointHandler<LineBreakpoint>(NativeBreakpoint::class.java) {
    override fun registerBreakpoint(breakpoint: LineBreakpoint) {
      val pos = breakpoint.sourcePosition ?: return
      points[breakpoint] = pos
      if (configured) sync(pos.file)
    }

    override fun unregisterBreakpoint(breakpoint: LineBreakpoint, temporary: Boolean) {
      val pos = points.remove(breakpoint) ?: return
      if (configured) sync(pos.file)
    }
  }

  override fun getBreakpointHandlers(): Array<XBreakpointHandler<*>> = arrayOf(breakpoints)
  override fun doGetProcessHandler(): ProcessHandler = handler
  override fun createConsole() = TextConsoleBuilderFactory.getInstance().createBuilder(session.project).console.apply {
    attachToProcess(handler)
  }

  override fun getEditorsProvider() = object : XDebuggerEditorsProvider() {
    override fun getFileType() = PlainTextFileType.INSTANCE

    override fun createDocument(
      project: Project, expression: XExpression, sourcePosition: XSourcePosition?, mode: EvaluationMode, context: String?,
    ) = EditorFactory.getInstance().createDocument(expression.expression)
  }

  private fun forward(stream: InputStream, error: Boolean) {
    pool.execute {
      val kind = if (error) ProcessOutputTypes.STDERR else ProcessOutputTypes.STDOUT
      try {
        stream.reader().use { reader ->
          val buffer = CharArray(4096)
          while (true) {
            val size = reader.read(buffer)
            if (size < 0) break
            handler.notifyTextAvailable(String(buffer, 0, size), kind)
          }
        }
      }
      catch (e: IOException) {
        fail(e)
      }
    }
  }

  private fun startAdapter(library: Path): Socket? {
    val token = UUID.randomUUID().toString()
    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { local ->
      listener = local
      if (closed.get()) return null
      local.soTimeout = 30_000
      val command = GeneralCommandLine(tool("debugger/adapter/codelldb"), "--liblldb", library.toString(),
                                       "--connect", local.localPort.toString(), "--auth-token", token)
      val process = command.withWorkDirectory(root.toFile()).createProcess()
      adapter = process
      if (closed.get()) {
        process.destroyForcibly()
        return null
      }
      process.onExit().thenAccept { finish(it.exitValue()) }
      forward(process.inputStream, false)
      forward(process.errorStream, true)
      val socket = local.accept()
      channel = socket
      if (closed.get()) {
        socket.close()
        return null
      }
      socket.soTimeout = 10_000
      val header = "Auth-Token: $token\r\n".toByteArray(Charsets.US_ASCII)
      val actual = socket.getInputStream().readNBytes(header.size)
      check(MessageDigest.isEqual(actual, header)) { Text.msg("debug.authentication") }
      socket.soTimeout = 0
      socket.tcpNoDelay = true
      return socket
    }
  }

  override fun sessionInitialized() {
    pool.execute {
      try {
        val library = when {
          SystemInfo.isWindows -> "bin/liblldb.dll"
          SystemInfo.isMac -> "lib/liblldb.dylib"
          else -> "lib/liblldb.so"
        }
        val lib = Path.of(PathManager.getHomePath(), "highplant/debugger/lldb", library)
        val socket = startAdapter(lib) ?: return@execute
        val client = DSPLauncher.createClientLauncher(this, socket.getInputStream(), socket.getOutputStream(), pool) { it }
        val connection = client.remoteProxy
        server = connection
        client.startListening()
        connection.initialize(InitializeRequestArguments().apply {
          adapterID = "lldb"
          clientID = "highplant"
          linesStartAt1 = true
          columnsStartAt1 = true
          pathFormat = "path"
          supportsRunInTerminalRequest = false
        }).orTimeout(30, TimeUnit.SECONDS).thenCompose {
          if (remote.isEmpty()) {
            connection.launch(mapOf(
              "program" to program.executable.toString(), "cwd" to root.toString(), "args" to args,
              "terminal" to "console", "sourceLanguages" to if (rust) listOf("rust") else listOf("c", "cpp"),
            ))
          }
          else {
            require(validDebugAddress(remote)) { Text.msg("cargo.remote.invalid") }
            handler.notifyTextAvailable(Text.msg("cargo.debug.attach", remote, program.executable) + "\n", ProcessOutputTypes.SYSTEM)
            connection.attach(mapOf(
              "program" to program.executable.toString(), "sourceLanguages" to listOf("rust"), "stopOnEntry" to true,
              "processCreateCommands" to listOf("script lldb.debugger.SetAsync(False)", "gdb-remote $remote"),
            )).orTimeout(30, TimeUnit.SECONDS)
          }
        }.whenComplete { _, error -> if (error != null) fail(error) }
      }
      catch (e: Exception) {
        fail(e)
      }
    }
  }

  private fun sync(file: VirtualFile): CompletableFuture<*> {
    val connection = server ?: return CompletableFuture.completedFuture(null)
    val records = points.entries.filter { it.value.file == file }.sortedBy { it.value.line }
    val sourcePoints = records.map { (point, position) ->
      SourceBreakpoint().apply {
        line = position.line + 1
        condition = point.conditionExpression?.expression
      }
    }.toMutableList()
    temporary?.takeIf { it.file == file }?.let { pos ->
      sourcePoints.add(SourceBreakpoint().apply { line = pos.line + 1 })
    }
    val request = SetBreakpointsArguments().apply {
      source = Source().apply { path = FileUtil.toSystemDependentName(file.path) }
      breakpoints = sourcePoints.toTypedArray()
    }
    return connection.setBreakpoints(request).thenAccept { response ->
      onUi {
        records.zip(response.breakpoints.toList()).forEach { (record, hit) ->
          if (points.containsKey(record.key)) {
            if (hit.isVerified) session.setBreakpointVerified(record.key)
            else session.setBreakpointInvalid(record.key, hit.message ?: Text.msg("debug.breakpoint.invalid"))
          }
        }
      }
    }
  }

  override fun initialized() {
    configured = true
    val pending = points.values.map { it.file }.distinct().map { sync(it) }
    CompletableFuture.allOf(*pending.toTypedArray()).thenCompose {
      requireNotNull(server).configurationDone(ConfigurationDoneArguments())
    }.whenComplete { _, problem -> if (problem != null) fail(problem) }
  }

  private fun onUi(action: () -> Unit) {
    ApplicationManager.getApplication().invokeLater {
      if (!closed.get() && !session.isStopped && !session.project.isDisposed) action()
    }
  }

  override fun stopped(args: StoppedEventArguments) {
    val connection = server ?: return
    if (ending.get() || closed.get()) return
    val current = DebugPause(connection)
    pause.getAndSet(current)?.invalidate()
    activeThread = args.threadId ?: activeThread
    temporary?.let {
      temporary = null
      sync(it.file)
    }
    val id = activeThread
    val trace = current.send { it.stackTrace(StackTraceArguments().apply { threadId = id }) } ?: return
    trace.thenAccept { response ->
      val frames = response.stackFrames.map { NativeFrame(current, it) }
      val context = NativeContext(id, frames)
      onUi { if (current.active) session.positionReached(context) }
    }.whenComplete { _, problem -> if (problem != null && current.active) fail(problem) }
  }

  override fun output(args: OutputEventArguments) {
    handler.notifyTextAvailable(args.output, if (args.category == "stderr") ProcessOutputTypes.STDERR else ProcessOutputTypes.STDOUT)
  }

  override fun exited(args: ExitedEventArguments) {
    exitCode = args.exitCode
  }

  override fun terminated(args: TerminatedEventArguments) = stop()

  // CodeLLDB cancels outstanding reads on step, resume and disconnect.
  private fun finishReads(current: DebugPause?): CompletableFuture<Unit> =
    current?.invalidate()?.completeOnTimeout(Unit, 2, TimeUnit.SECONDS) ?: CompletableFuture.completedFuture(Unit)

  private fun request(op: (IDebugProtocolServer) -> CompletableFuture<*>) {
    val connection = server ?: return
    val current = pause.get()
    finishReads(current).thenCompose {
      if (ending.get() || closed.get() || pause.get() !== current) CompletableFuture.completedFuture(Unit)
      else op(connection).thenApply { Unit }
    }.whenComplete { _, error -> if (error != null) fail(error) }
  }

  override fun startPausing() = request { it.pause(PauseArguments().apply { threadId = activeThread }) }
  override fun startStepOver(context: XSuspendContext?) = request { it.next(NextArguments().apply { threadId = activeThread }) }
  override fun startStepInto(context: XSuspendContext?) = request { it.stepIn(StepInArguments().apply { threadId = activeThread }) }
  override fun startStepOut(context: XSuspendContext?) = request { it.stepOut(StepOutArguments().apply { threadId = activeThread }) }
  override fun resume(context: XSuspendContext?) = request { it.continue_(ContinueArguments().apply { threadId = activeThread }) }

  override fun runToPosition(position: XSourcePosition, context: XSuspendContext?) {
    temporary = position
    sync(position.file).whenComplete { _, error -> if (error == null) resume(context) else fail(error) }
  }

  private fun fail(error: Throwable) {
    if (ending.get() || closed.get()) return
    handler.notifyTextAvailable(Text.msg("debug.failure", error.message ?: error.javaClass.name) + "\n", ProcessOutputTypes.STDERR)
    exitCode = 1
    stop()
  }

  override fun stop() {
    if (!ending.compareAndSet(false, true)) return
    val ready = finishReads(pause.getAndSet(null))
    val connection = server
    if (connection == null) finish(exitCode)
    else {
      ready.thenCompose {
        connection.disconnect(DisconnectArguments().apply { terminateDebuggee = remote.isEmpty() }).orTimeout(3, TimeUnit.SECONDS)
      }.whenComplete { _, _ -> finish(exitCode) }
    }
  }

  private fun finish(status: Int) {
    if (!closed.compareAndSet(false, true)) return
    pause.getAndSet(null)?.invalidate()
    for (resource in listOfNotNull(listener, channel)) {
      try {
        resource.close()
      }
      catch (_: IOException) {
        // The adapter can close the connection first.
      }
    }
    adapter?.let { process -> if (process.isAlive) process.destroy() }
    handler.finish(if (exitCode != 0) exitCode else status)
    pool.shutdown()
  }
}
