// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant

import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColoredTextContainer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XSuspendContext
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import java.util.concurrent.CompletableFuture
import org.eclipse.lsp4j.debug.EvaluateArguments
import org.eclipse.lsp4j.debug.ScopesArguments
import org.eclipse.lsp4j.debug.StackFrame
import org.eclipse.lsp4j.debug.VariablesArguments
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer

internal class NativeContext(id: Int, frames: List<NativeFrame>) : XSuspendContext() {
  private val stack = object : XExecutionStack(Text.msg("debug.thread", id)) {
    override fun getTopFrame(): XStackFrame? = frames.firstOrNull()
    override fun computeStackFrames(firstFrameIndex: Int, container: XStackFrameContainer) {
      container.addStackFrames(frames.drop(firstFrameIndex), true)
    }
  }

  override fun getActiveExecutionStack(): XExecutionStack = stack
}

/** LLDB can reuse the same frame and variable IDs after a step. */
internal class DebugPause(private val server: IDebugProtocolServer) {
  private val pending = mutableSetOf<CompletableFuture<*>>()
  @Volatile var active = true
    private set

  @Synchronized
  fun invalidate(): CompletableFuture<Unit> {
    active = false
    // An unavailable variable must not prevent the program from resuming.
    return CompletableFuture.allOf(*pending.toTypedArray()).handle { _, _ -> }
  }

  @Synchronized
  fun <T> send(request: (IDebugProtocolServer) -> CompletableFuture<T>): CompletableFuture<T>? {
    if (!active) return null
    val response = request(server)
    pending.add(response)
    response.whenComplete { _, _ -> synchronized(this) { pending.remove(response) } }
    return response
  }
}

internal class NativeFrame(private val pause: DebugPause, private val frame: StackFrame) : XStackFrame() {
  private val position: XSourcePosition? = frame.source?.path?.let { path ->
    LocalFileSystem.getInstance().findFileByPath(FileUtil.toSystemIndependentName(path))?.let {
      XDebuggerUtil.getInstance().createPosition(it, (frame.line - 1).coerceAtLeast(0))
    }
  }

  override fun getSourcePosition(): XSourcePosition? = position

  override fun customizePresentation(component: ColoredTextContainer) {
    component.append(frame.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
    position?.let { component.append("  " + it.file.name + ":" + frame.line, SimpleTextAttributes.GRAYED_ATTRIBUTES) }
  }

  override fun computeChildren(node: XCompositeNode) {
    if (node.isObsolete) return
    val request = pause.send { it.scopes(ScopesArguments().apply { frameId = frame.id }) } ?: return
    request.whenComplete { data, error ->
      if (!pause.active || node.isObsolete) return@whenComplete
      if (error != null) {
        node.setErrorMessage(error.message ?: Text.msg("debug.not.available"))
        return@whenComplete
      }
      val scopes = data.scopes
      val rows = XValueChildrenList()
      for (scope in scopes.drop(1)) {
        rows.add(scope.name, NativeValue(pause, "", null, scope.variablesReference))
      }
      if (scopes.isEmpty()) node.addChildren(rows, true)
      else variables(pause, node, scopes.first().variablesReference, rows)
    }
  }

  override fun getEvaluator(): XDebuggerEvaluator = object : XDebuggerEvaluator() {
    override fun evaluate(expression: String, callback: XEvaluationCallback, expressionPosition: XSourcePosition?) {
      val args = EvaluateArguments().apply {
        this.expression = expression
        frameId = frame.id
        context = "watch"
      }
      val request = pause.send { it.evaluate(args) } ?: return callback.errorOccurred(Text.msg("debug.resumed"))
      request.whenComplete { result, error ->
        if (!pause.active) callback.errorOccurred(Text.msg("debug.resumed"))
        else if (error != null) callback.errorOccurred(error.message ?: Text.msg("debug.not.available"))
        else callback.evaluated(NativeValue(pause, result.result, result.type, result.variablesReference))
      }
    }
  }
}

private class NativeValue(
  private val pause: DebugPause,
  private val value: String,
  private val type: String?,
  private val ref: Int,
) : XValue() {
  override fun computePresentation(node: XValueNode, place: XValuePlace) {
    node.setPresentation(null, type, value, ref != 0)
  }

  override fun computeChildren(node: XCompositeNode) = variables(pause, node, ref, XValueChildrenList())
}

private fun variables(pause: DebugPause, node: XCompositeNode, ref: Int, rows: XValueChildrenList) {
  if (node.isObsolete) return
  val request = pause.send { it.variables(VariablesArguments().apply { variablesReference = ref }) } ?: return
  request.whenComplete { reply, error ->
    if (!pause.active || node.isObsolete) return@whenComplete
    if (error != null) node.setErrorMessage(error.message ?: Text.msg("debug.not.available"))
    else {
      for (v in reply.variables) {
        rows.add(v.name, NativeValue(pause, v.value, v.type, v.variablesReference))
      }
      node.addChildren(rows, true)
    }
  }
}
