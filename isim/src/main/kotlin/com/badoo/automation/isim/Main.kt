package com.badoo.automation.isim

import com.badoo.automation.isim.cli.Cli
import com.badoo.automation.isim.client.HttpDeviceServerClient
import com.badoo.automation.isim.config.Config
import com.badoo.automation.isim.config.LocalState
import com.badoo.automation.isim.tools.ToolCatalog
import com.badoo.automation.isim.tools.ToolContext
import java.nio.file.Path
import kotlin.system.exitProcess

private const val VERSION = "0.1.0"

fun main(args: Array<String>) {
    val env = System.getenv()
    val home = Path.of(System.getProperty("user.home"))
    val stateDir = Config.stateDir(env, home)
    val state = LocalState(stateDir.resolve("state.json"), LocalState.workspaceOf(Path.of("").toAbsolutePath()))
    val contextFor = { urlOverride: String? ->
        ToolContext({ HttpDeviceServerClient(Config.load(env, home, urlOverride, System.err::println)) }, state, stateDir)
    }
    exitProcess(Cli(ToolCatalog.all, "$VERSION (agent API ${HttpDeviceServerClient.CONTRACT_VERSION})", contextFor, System.out, System.err).run(args.toList()))
}
