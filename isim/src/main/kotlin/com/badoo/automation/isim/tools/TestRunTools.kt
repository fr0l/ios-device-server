package com.badoo.automation.isim.tools

import com.badoo.automation.isim.tools.ParamType.INTEGER
import com.badoo.automation.isim.tools.ParamType.STRING
import com.badoo.automation.isim.tools.ParamType.STRING_LIST
import com.badoo.automation.isim.tools.ParamType.STRING_MAP

/** XCTest runs of TeamCity test products, sharded over pool simulators (server endpoints provisional). */
internal object TestRunTools {
    private val RUN_ID = Param("run_id", STRING, "Test run id from `isim test start`", required = true, positional = true)

    val all: List<Tool> = listOf(
        Tool(
            "test_run_start", listOf("test", "start"),
            "Run TeamCity build-for-testing products (xctestrun) with test-without-building on N pool simulators, " +
                "with retries of failed tests on fresh simulators. Returns run_id; poll `isim test status`.",
            // Test runs need build-for-testing products, not an uploaded app.
            AppTools.SOURCE_PARAMS.filter { it.name != "app" } + listOf(
                Param("xctestrun", STRING, "xctestrun file name inside the products, when there are several"),
                Param("only_testing", STRING_LIST, "Target[/Class[/method]], repeatable"),
                Param("skip_testing", STRING_LIST, "Target[/Class[/method]], repeatable"),
                Param("shards", INTEGER, "Parallel simulators (default 1)"),
                Param("retries", INTEGER, "Re-runs of failed tests, 0-3 (default 0)"),
                Param("timeout_min", INTEGER, "Whole-run timeout in minutes"),
                Param("env", STRING_MAP, "Environment for the tests, {KEY: value}; CLI: --env KEY=VALUE"),
            ),
            leaseScoped = false,
        ) { args ->
            val request = jsonOf(
                "source" to AppTools.source(this, args, required = true),
                "xctestrun" to args.string("xctestrun"), "only_testing" to args.array("only_testing"),
                "skip_testing" to args.array("skip_testing"), "shards" to args.long("shards"),
                "retries" to args.long("retries"), "timeout_min" to args.long("timeout_min"), "env" to args.obj("env"),
            )
            ToolResult.Json(client.startTestRun(request))
        },

        Tool(
            "test_run_status", listOf("test", "status"), "Progress of a test run: state and passed/failed/flaky/skipped counts.",
            listOf(RUN_ID), leaseScoped = false,
        ) { args -> ToolResult.Json(client.testRun(args.requireString("run_id"))) },

        Tool(
            "test_run_results", listOf("test", "results"),
            "Results of a finished run: summary, failures with file:line, xcresult and JUnit URLs.",
            listOf(RUN_ID), leaseScoped = false,
        ) { args -> ToolResult.Json(client.testRunResults(args.requireString("run_id"))) },

        Tool(
            "test_run_cancel", listOf("test", "cancel"), "Cancel a test run and release its simulators.",
            listOf(RUN_ID), leaseScoped = false,
        ) { args -> ToolResult.Json(client.cancelTestRun(args.requireString("run_id"))) },
    )
}
