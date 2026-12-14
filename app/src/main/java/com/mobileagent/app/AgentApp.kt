package com.mobileagent.app

import android.app.Application
import com.mobileagent.app.agent.AgentController
import com.mobileagent.app.data.AppSettings
import com.mobileagent.app.data.ChatStore
import com.mobileagent.app.mcp.McpManager
import com.mobileagent.app.skills.SkillManager

class AgentApp : Application() {
    lateinit var settings: AppSettings
        private set
    lateinit var chatStore: ChatStore
        private set
    lateinit var skills: SkillManager
        private set
    lateinit var controller: AgentController
        private set
    lateinit var mcp: McpManager
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = AppSettings(this)
        chatStore = ChatStore(this)
        skills = SkillManager(this)
        mcp = McpManager(this)
        controller = AgentController(this)
        com.mobileagent.app.device.FloatingBubble.start(this)
    }

    companion object {
        lateinit var instance: AgentApp
            private set
    }
}
