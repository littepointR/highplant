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

internal class NativeFrame(private val server: IDebugProtocolServer, private val frame: StackFrame) : XStackFrame() {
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
    server.scopes(ScopesArguments().apply { frameId = frame.id }).whenComplete { data, error ->
      if (node.isObsolete) return@whenComplete
      if (error != null) {
        node.setErrorMessage(error.message ?: Text.msg("debug.not.available"))
        return@whenComplete
      }
      val scopes = data.scopes
      val rows = XValueChildrenList()
      for (scope in scopes.drop(1)) {
        rows.add(scope.name, NativeValue(server, "", null, scope.variablesReference))
      }
      if (scopes.isEmpty()) node.addChildren(rows, true)
      else variables(server, node, scopes.first().variablesReference, rows)
    }
  }

  override fun getEvaluator(): XDebuggerEvaluator = object : XDebuggerEvaluator() {
    override fun evaluate(expression: String, callback: XEvaluationCallback, expressionPosition: XSourcePosition?) {
      val args = EvaluateArguments().apply {
        this.expression = expression
        frameId = frame.id
        context = "watch"
      }
      server.evaluate(args).whenComplete { result, error ->
        if (error != null) callback.errorOccurred(error.message ?: Text.msg("debug.not.available"))
        else callback.evaluated(NativeValue(server, result.result, result.type, result.variablesReference))
      }
    }
  }
}

private class NativeValue(
  private val server: IDebugProtocolServer,
  private val value: String,
  private val type: String?,
  private val ref: Int,
) : XValue() {
  override fun computePresentation(node: XValueNode, place: XValuePlace) {
    node.setPresentation(null, type, value, ref != 0)
  }

  override fun computeChildren(node: XCompositeNode) = variables(server, node, ref, XValueChildrenList())
}

private fun variables(server: IDebugProtocolServer, node: XCompositeNode, ref: Int, rows: XValueChildrenList) {
  server.variables(VariablesArguments().apply { variablesReference = ref }).whenComplete { reply, error ->
    if (node.isObsolete) return@whenComplete
    if (error != null) node.setErrorMessage(error.message ?: Text.msg("debug.not.available"))
    else {
      for (v in reply.variables) {
        rows.add(v.name, NativeValue(server, v.value, v.type, v.variablesReference))
      }
      node.addChildren(rows, true)
    }
  }
}
