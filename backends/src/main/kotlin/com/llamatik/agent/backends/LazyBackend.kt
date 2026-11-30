package com.llamatik.agent.backends

import com.llamatik.agent.core.backend.AssistantBackend
import com.llamatik.agent.core.backend.GenerationCallbacks
import com.llamatik.agent.core.backend.GenerationHandle
import com.llamatik.agent.core.backend.GenerationRequest

/** A backend that is only built (a model loaded, a server connected) when it is first used. */
class LazyBackend(private val handle: Lazy<BackendHandle>) : AssistantBackend {
    override fun isModelLoaded() = handle.value.backend.isModelLoaded()
    override fun selectedModelLabel() = handle.value.backend.selectedModelLabel()
    override fun isBaseModel() = handle.value.backend.isBaseModel()
    override fun generate(request: GenerationRequest, callbacks: GenerationCallbacks): GenerationHandle =
        handle.value.backend.generate(request, callbacks)
}
