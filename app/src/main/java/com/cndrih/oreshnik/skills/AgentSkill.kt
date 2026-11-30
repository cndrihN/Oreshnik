package com.cndrih.oreshnik.skills

data class AgentSkill(
    val id: String,
    val name: String,
    val description: String,
    val instructions: String,
    val enabled: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis(),
    val category: String = "Custom"
)
