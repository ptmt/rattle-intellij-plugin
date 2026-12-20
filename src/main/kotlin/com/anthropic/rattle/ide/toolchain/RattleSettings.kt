package com.anthropic.rattle.ide.toolchain

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

@Service(Service.Level.APP)
@State(
    name = "com.anthropic.rattle.ide.toolchain.RattleSettings",
    storages = [Storage("rattleToolchain.xml")],
)
class RattleSettings : PersistentStateComponent<RattleSettings.State> {
    data class State(
        var bazelPath: String = "",
        var rattlePath: String = "",
        var rattleFormatPath: String = "",
        var anttPath: String = "",
        var workspaceRoot: String = "",
        var enableAnTTLsp: Boolean = true,
    )

    private var currentState = State()

    override fun getState(): State = currentState

    override fun loadState(state: State) {
        currentState = state
    }

    var bazelPath: String
        get() = currentState.bazelPath
        set(value) {
            currentState.bazelPath = value
        }

    var rattlePath: String
        get() = currentState.rattlePath
        set(value) {
            currentState.rattlePath = value
        }

    var rattleFormatPath: String
        get() = currentState.rattleFormatPath
        set(value) {
            currentState.rattleFormatPath = value
        }

    var anttPath: String
        get() = currentState.anttPath
        set(value) {
            currentState.anttPath = value
        }

    var workspaceRoot: String
        get() = currentState.workspaceRoot
        set(value) {
            currentState.workspaceRoot = value
        }

    var enableAnTTLsp: Boolean
        get() = currentState.enableAnTTLsp
        set(value) {
            currentState.enableAnTTLsp = value
        }

    companion object {
        @JvmStatic
        fun getInstance(): RattleSettings =
            ApplicationManager.getApplication().getService(RattleSettings::class.java)
    }
}
