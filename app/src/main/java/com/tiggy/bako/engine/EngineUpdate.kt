package com.tiggy.bako.engine

data class EngineUpdate(
    val progress: Float?,
    val stage: String,
    val log: String? = null
)
