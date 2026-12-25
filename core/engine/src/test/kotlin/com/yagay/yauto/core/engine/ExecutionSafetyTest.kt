package com.yagay.yauto.core.engine

import com.yagay.yauto.core.capability.*
import com.yagay.yauto.core.logging.*
import com.yagay.yauto.core.model.*
import com.yagay.yauto.core.registry.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ExecutionSafetyTest {
    private val registry = FeatureRegistry()
    private val tracer = InMemoryExecutionTracer()
    private fun engine(resolver: FlowResolver = EmptyFlowResolver) =
        AutomationEngine(registry, CapabilityClient { CapabilityResult(false) }, tracer, resolver)
    private fun rule(nodes: List<ActionNode>, timeout: Long = 1000) = Automation(AutomationId("safety"), "Safety",
        onEvent = nodes, executionPolicy = ExecutionPolicy(maxRuntimeMs = timeout))

    @Test fun `runtime deadline stops a suspended action`() = runBlocking {
        registry.registerAction(FeatureDescriptor(FeatureId("wait"), FeatureKind.ACTION, "wait", "", FeatureCategory.CORE)) { _, _ ->
            delay(60_000); ActionExecutionResult(true)
        }
        val result = engine().execute(rule(listOf(ActionNode.Action(NodeId("wait"), FeatureRef("wait"))), 50), AutomationPhase.EVENT)
        assertFalse(result.success)
        // Headless core tests deliberately resolve user-facing text to stable keys. Android installs
        // the resource-backed resolver at Application.onCreate().
        assertEquals("engine.execution_timeout", result.error)
        assertEquals(TraceKind.EXECUTION_END, tracer.snapshot().last().kind)
    }

    @Test fun `parent cancellation remains cancellation`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        registry.registerAction(FeatureDescriptor(FeatureId("wait"), FeatureKind.ACTION, "wait", "", FeatureCategory.CORE)) { _, _ ->
            entered.complete(Unit); awaitCancellation()
        }
        val job = async { engine().execute(rule(listOf(ActionNode.Action(NodeId("wait"), FeatureRef("wait")))), AutomationPhase.EVENT) }
        entered.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals("engine.execution_cancelled", tracer.snapshot().last().message)
    }

    @Test fun `try catches thrown feature exceptions and executes finally`() = runBlocking {
        registry.registerAction(FeatureDescriptor(FeatureId("throw"), FeatureKind.ACTION, "throw", "", FeatureCategory.CORE)) { _, _ -> error("feature failure") }
        registry.registerAction(FeatureDescriptor(FeatureId("finally"), FeatureKind.ACTION, "finally", "", FeatureCategory.CORE)) { _, ctx ->
            ctx.variables.set("finished", ConfigValue.BooleanValue(true)); ActionExecutionResult(true)
        }
        val result = engine().execute(rule(listOf(ActionNode.Try(NodeId("try"),
            listOf(ActionNode.Action(NodeId("throw"), FeatureRef("throw"))),
            onError = listOf(ActionNode.Return(NodeId("handled"), ConfigValue.StringValue("handled"))),
            finallyActions = listOf(ActionNode.Action(NodeId("finally"), FeatureRef("finally")))))), AutomationPhase.EVENT)
        assertTrue(result.success)
        assertEquals(ConfigValue.StringValue("handled"), result.returnValue)
        assertEquals(ConfigValue.BooleanValue(true), result.variables["finished"])
    }

    @Test fun `recursive flows fail with a bounded depth`() = runBlocking {
        val call = ActionNode.CallFlow(NodeId("call"), FlowId("recursive"))
        val result = engine(FlowResolver { Flow(FlowId("recursive"), "Recursive", actions = listOf(call)) })
            .execute(rule(listOf(call)), AutomationPhase.EVENT)
        assertFalse(result.success)
        assertTrue(result.error!!.contains("depth"))
    }

    @Test fun `do while runs once before checking a false condition`() = runBlocking {
        val node = ActionNode.DoWhile(NodeId("do"), PredicateNode.Literal(false),
            listOf(ActionNode.Return(NodeId("body"), ConfigValue.StringValue("ran"))))
        val result = engine().execute(rule(listOf(node)), AutomationPhase.EVENT)
        assertTrue(result.success)
        assertEquals(ConfigValue.StringValue("ran"), result.returnValue)
    }

    @Test fun `do while break exits the loop rather than the automation`() = runBlocking {
        val node = ActionNode.DoWhile(NodeId("do"), PredicateNode.Literal(true),
            listOf(ActionNode.Break(NodeId("break"))))
        val result = engine().execute(rule(listOf(node,
            ActionNode.Return(NodeId("after"), ConfigValue.StringValue("finished")))), AutomationPhase.EVENT)
        assertTrue(result.success)
        assertEquals(ConfigValue.StringValue("finished"), result.returnValue)
    }

    @Test fun `loop limits fail rather than silently truncate work`() = runBlocking {
        val nodes = listOf(
            ActionNode.Repeat(NodeId("repeat"), 3, emptyList()),
            ActionNode.While(NodeId("while"), PredicateNode.Literal(true), emptyList()),
            ActionNode.DoWhile(NodeId("do"), PredicateNode.Literal(true), emptyList()),
            ActionNode.ForEach(NodeId("each"), List(3) { ConfigValue.NullValue }, "item", emptyList()),
        )
        for (node in nodes) {
            val automation = rule(listOf(node)).copy(executionPolicy = ExecutionPolicy(maxLoopIterations = 2))
            val result = engine().execute(automation, AutomationPhase.EVENT)
            assertFalse(node::class.simpleName, result.success)
            assertTrue(result.error!!.contains("limit"))
        }
    }

    @Test fun `no node timeout waits for the condition past the configured node deadline`() = runBlocking {
        var evaluations = 0
        registry.registerCondition(
            FeatureDescriptor(FeatureId("eventually"), FeatureKind.CONDITION, "eventually", "", FeatureCategory.CORE)
        ) { _, _ -> ++evaluations >= 2 }
        val wait = ActionNode.WaitUntil(NodeId("wait"), PredicateNode.Condition(FeatureRef("eventually")),
            timeoutMs = 1L, pollIntervalMs = 100L, unlimited = true)
        val result = engine().execute(rule(listOf(wait), timeout = 2_000L), AutomationPhase.EVENT)
        assertTrue(result.success)
        assertEquals(2, evaluations)
    }

    @Test fun `no node timeout remains bounded by overall automation timeout`() = runBlocking {
        val wait = ActionNode.WaitUntil(NodeId("wait"), PredicateNode.Literal(false),
            pollIntervalMs = 100L, unlimited = true)
        val result = engine().execute(rule(listOf(wait), timeout = 150L), AutomationPhase.EVENT)
        assertFalse(result.success)
        assertEquals("engine.execution_timeout", result.error)
    }

    @Test fun `for each reads the named runtime list in order`() = runBlocking {
        val seen = mutableListOf<ConfigValue>()
        registry.registerAction(FeatureDescriptor(FeatureId("collect"), FeatureKind.ACTION, "collect", "", FeatureCategory.CORE)) { _, ctx ->
            seen += requireNotNull(ctx.variables.get("item"))
            ActionExecutionResult(true)
        }
        val node = ActionNode.ForEach(
            NodeId("each"), listOf(ConfigValue.StringValue("static")), "item",
            listOf(ActionNode.Action(NodeId("collect"), FeatureRef("collect"))),
            sourceVariable = " items ",
        )
        val items = listOf(ConfigValue.StringValue("first"), ConfigValue.NumberValue(2.0))
        val result = engine().execute(rule(listOf(node)), AutomationPhase.EVENT,
            mapOf("items" to ConfigValue.ListValue(items)))
        assertTrue(result.success)
        assertEquals(items, seen)
    }

    @Test fun `for each does not fall back to literal items or exceed loop limits`() = runBlocking {
        val node = ActionNode.ForEach(
            NodeId("each"), listOf(ConfigValue.NullValue), "item", emptyList(),
            sourceVariable = "items",
        )
        val automation = rule(listOf(node)).copy(executionPolicy = ExecutionPolicy(maxLoopIterations = 2))
        for (variables in listOf(emptyMap(), mapOf("items" to ConfigValue.StringValue("not a list")))) {
            val result = engine().execute(automation, AutomationPhase.EVENT, variables)
            assertFalse(result.success)
            assertEquals("feature.variable_not_list", result.error)
            assertFalse(result.variables.containsKey("item"))
        }
        val result = engine().execute(automation, AutomationPhase.EVENT,
            mapOf("items" to ConfigValue.ListValue(List(3) { ConfigValue.NullValue })))
        assertFalse(result.success)
        assertEquals("engine.foreach_limit", result.error)
        assertFalse(result.variables.containsKey("item"))
    }

    @Test fun `finally executes when the error handler also throws`() = runBlocking {
        registry.registerAction(FeatureDescriptor(FeatureId("throw"), FeatureKind.ACTION, "throw", "", FeatureCategory.CORE)) { _, _ -> error("handler failure") }
        registry.registerAction(FeatureDescriptor(FeatureId("cleanup"), FeatureKind.ACTION, "cleanup", "", FeatureCategory.CORE)) { _, ctx ->
            ctx.variables.set("cleaned", ConfigValue.BooleanValue(true)); ActionExecutionResult(true)
        }
        val action = ActionNode.Action(NodeId("throw"), FeatureRef("throw"))
        val result = engine().execute(rule(listOf(ActionNode.Try(NodeId("try"), listOf(action),
            onError = listOf(action), finallyActions = listOf(ActionNode.Action(NodeId("cleanup"), FeatureRef("cleanup")))))), AutomationPhase.EVENT)
        assertFalse(result.success)
        assertEquals(ConfigValue.BooleanValue(true), result.variables["cleaned"])
    }
}
