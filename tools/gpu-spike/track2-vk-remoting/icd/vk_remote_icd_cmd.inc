// Included by vk_remote_icd.c — local batched command-buffer recording & flush on vkEndCommandBuffer.

static VKAPI_ATTR VkResult VKAPI_CALL icd_BeginCommandBuffer(
        VkCommandBuffer commandBuffer, const VkCommandBufferBeginInfo *pBeginInfo) {
    IcdCmdBuf *cb = (IcdCmdBuf *)commandBuffer;
    if (!cb || !pBeginInfo) return VK_ERROR_INITIALIZATION_FAILED;
    rb_reset(&cb->stream);
    cb->begin_flags = pBeginInfo->flags;
    cb->has_inh = (pBeginInfo->pInheritanceInfo != NULL);
    if (cb->has_inh) cb->inh = *pBeginInfo->pInheritanceInfo;
    cb->recording = true;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_EndCommandBuffer(VkCommandBuffer commandBuffer) {
    IcdCmdBuf *cb = (IcdCmdBuf *)commandBuffer;
    if (!cb || !cb->dev) return VK_ERROR_DEVICE_LOST;
    cb->recording = false;
    RemBuf req; rb_init(&req, cb->stream.len + 128);
    rb_u64(&req, cb->dev->remote_id);
    rb_u64(&req, cb->remote_id);
    rb_u32(&req, cb->begin_flags);
    rb_u32(&req, cb->has_inh ? 1u : 0u);
    if (cb->has_inh) {
        rb_u64(&req, (uint64_t)cb->inh.renderPass);
        rb_u32(&req, cb->inh.subpass);
        rb_u64(&req, (uint64_t)cb->inh.framebuffer);
        rb_u32(&req, cb->inh.occlusionQueryEnable);
        rb_u32(&req, cb->inh.queryFlags);
        rb_u32(&req, cb->inh.pipelineStatistics);
    }
    rb_u32(&req, (uint32_t)cb->stream.len);
    if (cb->stream.len) rb_write(&req, cb->stream.data, cb->stream.len);
    RemBuf resp; rb_init(&resp, 64);
    VkResult vr = icd_rpc(cb->dev->inst, OP_SUBMIT_COMMAND_STREAM, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_ResetCommandBuffer(
        VkCommandBuffer commandBuffer, VkCommandBufferResetFlags flags) {
    IcdCmdBuf *cb = (IcdCmdBuf *)commandBuffer;
    if (!cb || !cb->dev) return VK_ERROR_DEVICE_LOST;
    rb_reset(&cb->stream);
    cb->recording = false;
    RemBuf req; rb_init(&req, 32);
    rb_u64(&req, cb->dev->remote_id);
    rb_u64(&req, cb->remote_id);
    rb_u32(&req, flags);
    RemBuf resp; rb_init(&resp, 32);
    VkResult vr = icd_rpc(cb->dev->inst, OP_RESET_COMMAND_BUFFER, 0, &req, &resp, NULL);
    rb_free(&req); rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBeginRenderPass(
        VkCommandBuffer commandBuffer, const VkRenderPassBeginInfo *pRenderPassBegin, VkSubpassContents contents) {
    IcdCmdBuf *cb = (IcdCmdBuf *)commandBuffer;
    RemBuf *s = &cb->stream;
    rb_u32(s, CMD_BEGIN_RENDER_PASS);
    rb_u64(s, (uint64_t)pRenderPassBegin->renderPass);
    rb_u64(s, (uint64_t)pRenderPassBegin->framebuffer);
    rb_write(s, &pRenderPassBegin->renderArea, sizeof(VkRect2D));
    rb_u32(s, pRenderPassBegin->clearValueCount);
    rb_u32(s, (uint32_t)contents);
    const VkRenderPassAttachmentBeginInfo *abi = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pRenderPassBegin->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_RENDER_PASS_ATTACHMENT_BEGIN_INFO) {
            abi = (const VkRenderPassAttachmentBeginInfo *)p;
            break;
        }
    }
    rb_u32(s, abi ? 1u : 0u);
    if (pRenderPassBegin->clearValueCount && pRenderPassBegin->pClearValues) {
        rb_write(s, pRenderPassBegin->pClearValues, pRenderPassBegin->clearValueCount * sizeof(VkClearValue));
    }
    if (abi) {
        rb_u32(s, abi->attachmentCount);
        for (uint32_t i = 0; i < abi->attachmentCount; ++i) rb_u64(s, (uint64_t)abi->pAttachments[i]);
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBeginRenderPass2(
        VkCommandBuffer commandBuffer, const VkRenderPassBeginInfo *pRenderPassBegin, const VkSubpassBeginInfo *pSubpassBeginInfo) {
    icd_CmdBeginRenderPass(commandBuffer, pRenderPassBegin, pSubpassBeginInfo ? pSubpassBeginInfo->contents : VK_SUBPASS_CONTENTS_INLINE);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdNextSubpass(VkCommandBuffer commandBuffer, VkSubpassContents contents) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_NEXT_SUBPASS);
    rb_u32(s, (uint32_t)contents);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdNextSubpass2(
        VkCommandBuffer commandBuffer, const VkSubpassBeginInfo *pSubpassBeginInfo, const VkSubpassEndInfo *pSubpassEndInfo) {
    (void)pSubpassEndInfo;
    icd_CmdNextSubpass(commandBuffer, pSubpassBeginInfo ? pSubpassBeginInfo->contents : VK_SUBPASS_CONTENTS_INLINE);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdEndRenderPass(VkCommandBuffer commandBuffer) {
    rb_u32(&((IcdCmdBuf *)commandBuffer)->stream, CMD_END_RENDER_PASS);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdEndRenderPass2(VkCommandBuffer commandBuffer, const VkSubpassEndInfo *pSubpassEndInfo) {
    (void)pSubpassEndInfo;
    icd_CmdEndRenderPass(commandBuffer);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBindPipeline(
        VkCommandBuffer commandBuffer, VkPipelineBindPoint pipelineBindPoint, VkPipeline pipeline) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BIND_PIPELINE);
    rb_u32(s, (uint32_t)pipelineBindPoint);
    rb_u64(s, (uint64_t)pipeline);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBindVertexBuffers(
        VkCommandBuffer commandBuffer, uint32_t firstBinding, uint32_t bindingCount,
        const VkBuffer *pBuffers, const VkDeviceSize *pOffsets) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BIND_VERTEX_BUFFERS);
    rb_u32(s, firstBinding); rb_u32(s, bindingCount);
    for (uint32_t i = 0; i < bindingCount; ++i) {
        rb_u64(s, (uint64_t)pBuffers[i]);
        rb_u64(s, pOffsets[i]);
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBindVertexBuffers2(
        VkCommandBuffer commandBuffer, uint32_t firstBinding, uint32_t bindingCount,
        const VkBuffer *pBuffers, const VkDeviceSize *pOffsets,
        const VkDeviceSize *pSizes, const VkDeviceSize *pStrides) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BIND_VERTEX_BUFFERS2);
    rb_u32(s, firstBinding); rb_u32(s, bindingCount);
    rb_u32(s, pSizes ? 1u : 0u); rb_u32(s, pStrides ? 1u : 0u);
    for (uint32_t i = 0; i < bindingCount; ++i) {
        rb_u64(s, (uint64_t)pBuffers[i]);
        rb_u64(s, pOffsets[i]);
        if (pSizes) rb_u64(s, pSizes[i]);
        if (pStrides) rb_u64(s, pStrides[i]);
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBindIndexBuffer(
        VkCommandBuffer commandBuffer, VkBuffer buffer, VkDeviceSize offset, VkIndexType indexType) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BIND_INDEX_BUFFER);
    rb_u64(s, (uint64_t)buffer); rb_u64(s, offset); rb_u32(s, (uint32_t)indexType);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBindDescriptorSets(
        VkCommandBuffer commandBuffer, VkPipelineBindPoint pipelineBindPoint, VkPipelineLayout layout,
        uint32_t firstSet, uint32_t descriptorSetCount, const VkDescriptorSet *pDescriptorSets,
        uint32_t dynamicOffsetCount, const uint32_t *pDynamicOffsets) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BIND_DESC_SETS);
    rb_u32(s, (uint32_t)pipelineBindPoint); rb_u64(s, (uint64_t)layout);
    rb_u32(s, firstSet); rb_u32(s, descriptorSetCount); rb_u32(s, dynamicOffsetCount);
    for (uint32_t i = 0; i < descriptorSetCount; ++i) rb_u64(s, (uint64_t)pDescriptorSets[i]);
    for (uint32_t i = 0; i < dynamicOffsetCount; ++i) rb_u32(s, pDynamicOffsets[i]);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdPushConstants(
        VkCommandBuffer commandBuffer, VkPipelineLayout layout, VkShaderStageFlags stageFlags,
        uint32_t offset, uint32_t size, const void *pValues) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_PUSH_CONSTANTS);
    rb_u64(s, (uint64_t)layout); rb_u32(s, stageFlags); rb_u32(s, offset); rb_u32(s, size);
    rb_write(s, pValues, size);
}

static uint32_t desc_write_kind(VkDescriptorType t) {
    switch (t) {
    case VK_DESCRIPTOR_TYPE_SAMPLER:
    case VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER:
    case VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE:
    case VK_DESCRIPTOR_TYPE_STORAGE_IMAGE:
    case VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT:
        return 1;
    case VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER:
    case VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER:
        return 3;
    default:
        return 2;
    }
}

static void serialize_desc_write(RemBuf *s, const VkWriteDescriptorSet *w, bool include_dst_set) {
    if (include_dst_set) rb_u64(s, (uint64_t)w->dstSet);
    rb_u32(s, w->dstBinding);
    rb_u32(s, w->dstArrayElement);
    rb_u32(s, w->descriptorCount);
    rb_u32(s, (uint32_t)w->descriptorType);
    uint32_t kind = desc_write_kind(w->descriptorType);
    rb_u32(s, kind);
    if (kind == 1) {
        for (uint32_t j = 0; j < w->descriptorCount; ++j) {
            rb_u64(s, (uint64_t)w->pImageInfo[j].sampler);
            rb_u64(s, (uint64_t)w->pImageInfo[j].imageView);
            rb_u32(s, (uint32_t)w->pImageInfo[j].imageLayout);
        }
    } else if (kind == 2) {
        for (uint32_t j = 0; j < w->descriptorCount; ++j) {
            rb_u64(s, (uint64_t)w->pBufferInfo[j].buffer);
            rb_u64(s, w->pBufferInfo[j].offset);
            rb_u64(s, w->pBufferInfo[j].range);
        }
    } else {
        for (uint32_t j = 0; j < w->descriptorCount; ++j) rb_u64(s, (uint64_t)w->pTexelBufferView[j]);
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdPushDescriptorSetKHR(
        VkCommandBuffer commandBuffer, VkPipelineBindPoint pipelineBindPoint, VkPipelineLayout layout,
        uint32_t set, uint32_t descriptorWriteCount, const VkWriteDescriptorSet *pDescriptorWrites) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_PUSH_DESC_SET);
    rb_u32(s, (uint32_t)pipelineBindPoint); rb_u64(s, (uint64_t)layout);
    rb_u32(s, set); rb_u32(s, descriptorWriteCount);
    for (uint32_t i = 0; i < descriptorWriteCount; ++i) serialize_desc_write(s, &pDescriptorWrites[i], false);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetViewport(
        VkCommandBuffer commandBuffer, uint32_t firstViewport, uint32_t viewportCount, const VkViewport *pViewports) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_VIEWPORT); rb_u32(s, firstViewport); rb_u32(s, viewportCount);
    rb_write(s, pViewports, viewportCount * sizeof(VkViewport));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetScissor(
        VkCommandBuffer commandBuffer, uint32_t firstScissor, uint32_t scissorCount, const VkRect2D *pScissors) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_SCISSOR); rb_u32(s, firstScissor); rb_u32(s, scissorCount);
    rb_write(s, pScissors, scissorCount * sizeof(VkRect2D));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetLineWidth(VkCommandBuffer commandBuffer, float lineWidth) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_LINE_WIDTH); rb_f32(s, lineWidth);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDepthBias(
        VkCommandBuffer commandBuffer, float depthBiasConstantFactor, float depthBiasClamp, float depthBiasSlopeFactor) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_DEPTH_BIAS); rb_f32(s, depthBiasConstantFactor); rb_f32(s, depthBiasClamp); rb_f32(s, depthBiasSlopeFactor);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetBlendConstants(VkCommandBuffer commandBuffer, const float blendConstants[4]) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_BLEND_CONSTANTS); rb_write(s, blendConstants, 4 * sizeof(float));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDepthBounds(VkCommandBuffer commandBuffer, float minDepthBounds, float maxDepthBounds) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_DEPTH_BOUNDS); rb_f32(s, minDepthBounds); rb_f32(s, maxDepthBounds);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetStencilCompareMask(VkCommandBuffer commandBuffer, VkStencilFaceFlags faceMask, uint32_t compareMask) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_STENCIL_COMPARE_MASK); rb_u32(s, faceMask); rb_u32(s, compareMask);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetStencilWriteMask(VkCommandBuffer commandBuffer, VkStencilFaceFlags faceMask, uint32_t writeMask) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_STENCIL_WRITE_MASK); rb_u32(s, faceMask); rb_u32(s, writeMask);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetStencilReference(VkCommandBuffer commandBuffer, VkStencilFaceFlags faceMask, uint32_t reference) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_STENCIL_REFERENCE); rb_u32(s, faceMask); rb_u32(s, reference);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetCullMode(VkCommandBuffer commandBuffer, VkCullModeFlags cullMode) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_CULL_MODE); rb_u32(s, cullMode);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetFrontFace(VkCommandBuffer commandBuffer, VkFrontFace frontFace) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_FRONT_FACE); rb_u32(s, (uint32_t)frontFace);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetPrimitiveTopology(VkCommandBuffer commandBuffer, VkPrimitiveTopology primitiveTopology) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_PRIMITIVE_TOPOLOGY); rb_u32(s, (uint32_t)primitiveTopology);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetViewportWithCount(VkCommandBuffer commandBuffer, uint32_t viewportCount, const VkViewport *pViewports) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_VIEWPORT_WITH_COUNT); rb_u32(s, viewportCount);
    rb_write(s, pViewports, viewportCount * sizeof(VkViewport));
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetScissorWithCount(VkCommandBuffer commandBuffer, uint32_t scissorCount, const VkRect2D *pScissors) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_SCISSOR_WITH_COUNT); rb_u32(s, scissorCount);
    rb_write(s, pScissors, scissorCount * sizeof(VkRect2D));
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDepthTestEnable(VkCommandBuffer commandBuffer, VkBool32 depthTestEnable) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_DEPTH_TEST_ENABLE); rb_u32(s, depthTestEnable);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDepthWriteEnable(VkCommandBuffer commandBuffer, VkBool32 depthWriteEnable) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_DEPTH_WRITE_ENABLE); rb_u32(s, depthWriteEnable);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDepthCompareOp(VkCommandBuffer commandBuffer, VkCompareOp depthCompareOp) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_DEPTH_COMPARE_OP); rb_u32(s, (uint32_t)depthCompareOp);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDepthBoundsTestEnable(VkCommandBuffer commandBuffer, VkBool32 depthBoundsTestEnable) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_DEPTH_BOUNDS_TEST_ENABLE); rb_u32(s, depthBoundsTestEnable);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetStencilTestEnable(VkCommandBuffer commandBuffer, VkBool32 stencilTestEnable) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_STENCIL_TEST_ENABLE); rb_u32(s, stencilTestEnable);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetStencilOp(
        VkCommandBuffer commandBuffer, VkStencilFaceFlags faceMask, VkStencilOp failOp,
        VkStencilOp passOp, VkStencilOp depthFailOp, VkCompareOp compareOp) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_STENCIL_OP); rb_u32(s, faceMask);
    rb_u32(s, (uint32_t)failOp); rb_u32(s, (uint32_t)passOp); rb_u32(s, (uint32_t)depthFailOp); rb_u32(s, (uint32_t)compareOp);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetLineStipple(VkCommandBuffer commandBuffer, uint32_t lineStippleFactor, uint16_t lineStipplePattern) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_LINE_STIPPLE); rb_u32(s, lineStippleFactor); rb_u32(s, lineStipplePattern);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetSampleLocationsEXT(VkCommandBuffer commandBuffer, const VkSampleLocationsInfoEXT *pInfo) {
    if (!pInfo) return;
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_SAMPLE_LOCATIONS);
    rb_u32(s, (uint32_t)pInfo->sampleLocationsPerPixel);
    rb_write(s, &pInfo->sampleLocationGridSize, sizeof(VkExtent2D));
    rb_u32(s, pInfo->sampleLocationsCount);
    if (pInfo->sampleLocationsCount && pInfo->pSampleLocations) {
        rb_write(s, pInfo->pSampleLocations, pInfo->sampleLocationsCount * sizeof(VkSampleLocationEXT));
    }
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDeviceMask(VkCommandBuffer commandBuffer, uint32_t deviceMask) {
    (void)commandBuffer; (void)deviceMask;
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetFragmentShadingRateKHR(
        VkCommandBuffer commandBuffer, const VkExtent2D *pFragmentSize, const VkFragmentShadingRateCombinerOpKHR combinerOps[2]) {
    (void)commandBuffer; (void)pFragmentSize; (void)combinerOps;
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdDraw(
        VkCommandBuffer commandBuffer, uint32_t vertexCount, uint32_t instanceCount, uint32_t firstVertex, uint32_t firstInstance) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW); rb_u32(s, vertexCount); rb_u32(s, instanceCount); rb_u32(s, firstVertex); rb_u32(s, firstInstance);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdDrawIndexed(
        VkCommandBuffer commandBuffer, uint32_t indexCount, uint32_t instanceCount,
        uint32_t firstIndex, int32_t vertexOffset, uint32_t firstInstance) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW_INDEXED); rb_u32(s, indexCount); rb_u32(s, instanceCount);
    rb_u32(s, firstIndex); rb_i32(s, vertexOffset); rb_u32(s, firstInstance);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdDrawIndirect(
        VkCommandBuffer commandBuffer, VkBuffer buffer, VkDeviceSize offset, uint32_t drawCount, uint32_t stride) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW_INDIRECT); rb_u64(s, (uint64_t)buffer); rb_u64(s, offset); rb_u32(s, drawCount); rb_u32(s, stride);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdDrawIndexedIndirect(
        VkCommandBuffer commandBuffer, VkBuffer buffer, VkDeviceSize offset, uint32_t drawCount, uint32_t stride) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW_INDEXED_INDIRECT); rb_u64(s, (uint64_t)buffer); rb_u64(s, offset); rb_u32(s, drawCount); rb_u32(s, stride);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdDrawIndirectCount(
        VkCommandBuffer commandBuffer, VkBuffer buffer, VkDeviceSize offset,
        VkBuffer countBuffer, VkDeviceSize countBufferOffset, uint32_t maxDrawCount, uint32_t stride) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW_INDIRECT_COUNT); rb_u64(s, (uint64_t)buffer); rb_u64(s, offset);
    rb_u64(s, (uint64_t)countBuffer); rb_u64(s, countBufferOffset); rb_u32(s, maxDrawCount); rb_u32(s, stride);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdDrawIndexedIndirectCount(
        VkCommandBuffer commandBuffer, VkBuffer buffer, VkDeviceSize offset,
        VkBuffer countBuffer, VkDeviceSize countBufferOffset, uint32_t maxDrawCount, uint32_t stride) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW_INDEXED_INDIRECT_COUNT); rb_u64(s, (uint64_t)buffer); rb_u64(s, offset);
    rb_u64(s, (uint64_t)countBuffer); rb_u64(s, countBufferOffset); rb_u32(s, maxDrawCount); rb_u32(s, stride);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdDispatch(
        VkCommandBuffer commandBuffer, uint32_t groupCountX, uint32_t groupCountY, uint32_t groupCountZ) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DISPATCH); rb_u32(s, groupCountX); rb_u32(s, groupCountY); rb_u32(s, groupCountZ);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdDispatchBase(
        VkCommandBuffer commandBuffer, uint32_t bx, uint32_t by, uint32_t bz, uint32_t x, uint32_t y, uint32_t z) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DISPATCH_BASE); rb_u32(s, bx); rb_u32(s, by); rb_u32(s, bz); rb_u32(s, x); rb_u32(s, y); rb_u32(s, z);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdDispatchIndirect(VkCommandBuffer commandBuffer, VkBuffer buffer, VkDeviceSize offset) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DISPATCH_INDIRECT); rb_u64(s, (uint64_t)buffer); rb_u64(s, offset);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyBuffer(
        VkCommandBuffer commandBuffer, VkBuffer srcBuffer, VkBuffer dstBuffer, uint32_t regionCount, const VkBufferCopy *pRegions) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_BUFFER); rb_u64(s, (uint64_t)srcBuffer); rb_u64(s, (uint64_t)dstBuffer);
    rb_u32(s, regionCount); rb_write(s, pRegions, regionCount * sizeof(VkBufferCopy));
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyBuffer2(VkCommandBuffer commandBuffer, const VkCopyBufferInfo2 *pInfo) {
    VkBufferCopy regs[64];
    uint32_t c = pInfo->regionCount > 64 ? 64 : pInfo->regionCount;
    for (uint32_t i = 0; i < c; ++i) {
        regs[i].srcOffset = pInfo->pRegions[i].srcOffset;
        regs[i].dstOffset = pInfo->pRegions[i].dstOffset;
        regs[i].size = pInfo->pRegions[i].size;
    }
    icd_CmdCopyBuffer(commandBuffer, pInfo->srcBuffer, pInfo->dstBuffer, c, regs);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyImage(
        VkCommandBuffer commandBuffer, VkImage srcImage, VkImageLayout srcImageLayout,
        VkImage dstImage, VkImageLayout dstImageLayout, uint32_t regionCount, const VkImageCopy *pRegions) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_IMAGE); rb_u64(s, (uint64_t)srcImage); rb_u32(s, (uint32_t)srcImageLayout);
    rb_u64(s, (uint64_t)dstImage); rb_u32(s, (uint32_t)dstImageLayout);
    rb_u32(s, regionCount); rb_write(s, pRegions, regionCount * sizeof(VkImageCopy));
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyImage2(VkCommandBuffer commandBuffer, const VkCopyImageInfo2 *pInfo) {
    VkImageCopy regs[64];
    uint32_t c = pInfo->regionCount > 64 ? 64 : pInfo->regionCount;
    for (uint32_t i = 0; i < c; ++i) {
        regs[i].srcSubresource = pInfo->pRegions[i].srcSubresource;
        regs[i].srcOffset = pInfo->pRegions[i].srcOffset;
        regs[i].dstSubresource = pInfo->pRegions[i].dstSubresource;
        regs[i].dstOffset = pInfo->pRegions[i].dstOffset;
        regs[i].extent = pInfo->pRegions[i].extent;
    }
    icd_CmdCopyImage(commandBuffer, pInfo->srcImage, pInfo->srcImageLayout, pInfo->dstImage, pInfo->dstImageLayout, c, regs);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdBlitImage(
        VkCommandBuffer commandBuffer, VkImage srcImage, VkImageLayout srcImageLayout,
        VkImage dstImage, VkImageLayout dstImageLayout, uint32_t regionCount, const VkImageBlit *pRegions, VkFilter filter) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BLIT_IMAGE); rb_u64(s, (uint64_t)srcImage); rb_u32(s, (uint32_t)srcImageLayout);
    rb_u64(s, (uint64_t)dstImage); rb_u32(s, (uint32_t)dstImageLayout);
    rb_u32(s, regionCount); rb_u32(s, (uint32_t)filter);
    rb_write(s, pRegions, regionCount * sizeof(VkImageBlit));
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdBlitImage2(VkCommandBuffer commandBuffer, const VkBlitImageInfo2 *pInfo) {
    VkImageBlit regs[64];
    uint32_t c = pInfo->regionCount > 64 ? 64 : pInfo->regionCount;
    for (uint32_t i = 0; i < c; ++i) {
        regs[i].srcSubresource = pInfo->pRegions[i].srcSubresource;
        regs[i].srcOffsets[0] = pInfo->pRegions[i].srcOffsets[0];
        regs[i].srcOffsets[1] = pInfo->pRegions[i].srcOffsets[1];
        regs[i].dstSubresource = pInfo->pRegions[i].dstSubresource;
        regs[i].dstOffsets[0] = pInfo->pRegions[i].dstOffsets[0];
        regs[i].dstOffsets[1] = pInfo->pRegions[i].dstOffsets[1];
    }
    icd_CmdBlitImage(commandBuffer, pInfo->srcImage, pInfo->srcImageLayout, pInfo->dstImage, pInfo->dstImageLayout, c, regs, pInfo->filter);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyBufferToImage(
        VkCommandBuffer commandBuffer, VkBuffer srcBuffer, VkImage dstImage, VkImageLayout dstImageLayout,
        uint32_t regionCount, const VkBufferImageCopy *pRegions) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_BUFFER_TO_IMAGE); rb_u64(s, (uint64_t)srcBuffer);
    rb_u64(s, (uint64_t)dstImage); rb_u32(s, (uint32_t)dstImageLayout);
    rb_u32(s, regionCount); rb_write(s, pRegions, regionCount * sizeof(VkBufferImageCopy));
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyBufferToImage2(VkCommandBuffer commandBuffer, const VkCopyBufferToImageInfo2 *pInfo) {
    VkBufferImageCopy regs[64];
    uint32_t c = pInfo->regionCount > 64 ? 64 : pInfo->regionCount;
    for (uint32_t i = 0; i < c; ++i) {
        regs[i].bufferOffset = pInfo->pRegions[i].bufferOffset;
        regs[i].bufferRowLength = pInfo->pRegions[i].bufferRowLength;
        regs[i].bufferImageHeight = pInfo->pRegions[i].bufferImageHeight;
        regs[i].imageSubresource = pInfo->pRegions[i].imageSubresource;
        regs[i].imageOffset = pInfo->pRegions[i].imageOffset;
        regs[i].imageExtent = pInfo->pRegions[i].imageExtent;
    }
    icd_CmdCopyBufferToImage(commandBuffer, pInfo->srcBuffer, pInfo->dstImage, pInfo->dstImageLayout, c, regs);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyImageToBuffer(
        VkCommandBuffer commandBuffer, VkImage srcImage, VkImageLayout srcImageLayout,
        VkBuffer dstBuffer, uint32_t regionCount, const VkBufferImageCopy *pRegions) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_IMAGE_TO_BUFFER); rb_u64(s, (uint64_t)srcImage); rb_u32(s, (uint32_t)srcImageLayout);
    rb_u64(s, (uint64_t)dstBuffer); rb_u32(s, regionCount);
    rb_write(s, pRegions, regionCount * sizeof(VkBufferImageCopy));
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyImageToBuffer2(VkCommandBuffer commandBuffer, const VkCopyImageToBufferInfo2 *pInfo) {
    VkBufferImageCopy regs[64];
    uint32_t c = pInfo->regionCount > 64 ? 64 : pInfo->regionCount;
    for (uint32_t i = 0; i < c; ++i) {
        regs[i].bufferOffset = pInfo->pRegions[i].bufferOffset;
        regs[i].bufferRowLength = pInfo->pRegions[i].bufferRowLength;
        regs[i].bufferImageHeight = pInfo->pRegions[i].bufferImageHeight;
        regs[i].imageSubresource = pInfo->pRegions[i].imageSubresource;
        regs[i].imageOffset = pInfo->pRegions[i].imageOffset;
        regs[i].imageExtent = pInfo->pRegions[i].imageExtent;
    }
    icd_CmdCopyImageToBuffer(commandBuffer, pInfo->srcImage, pInfo->srcImageLayout, pInfo->dstBuffer, c, regs);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdResolveImage(
        VkCommandBuffer commandBuffer, VkImage srcImage, VkImageLayout srcImageLayout,
        VkImage dstImage, VkImageLayout dstImageLayout, uint32_t regionCount, const VkImageResolve *pRegions) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_RESOLVE_IMAGE); rb_u64(s, (uint64_t)srcImage); rb_u32(s, (uint32_t)srcImageLayout);
    rb_u64(s, (uint64_t)dstImage); rb_u32(s, (uint32_t)dstImageLayout);
    rb_u32(s, regionCount); rb_write(s, pRegions, regionCount * sizeof(VkImageResolve));
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdResolveImage2(VkCommandBuffer commandBuffer, const VkResolveImageInfo2 *pInfo) {
    VkImageResolve regs[64];
    uint32_t c = pInfo->regionCount > 64 ? 64 : pInfo->regionCount;
    for (uint32_t i = 0; i < c; ++i) {
        regs[i].srcSubresource = pInfo->pRegions[i].srcSubresource;
        regs[i].srcOffset = pInfo->pRegions[i].srcOffset;
        regs[i].dstSubresource = pInfo->pRegions[i].dstSubresource;
        regs[i].dstOffset = pInfo->pRegions[i].dstOffset;
        regs[i].extent = pInfo->pRegions[i].extent;
    }
    icd_CmdResolveImage(commandBuffer, pInfo->srcImage, pInfo->srcImageLayout, pInfo->dstImage, pInfo->dstImageLayout, c, regs);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdClearColorImage(
        VkCommandBuffer commandBuffer, VkImage image, VkImageLayout imageLayout,
        const VkClearColorValue *pColor, uint32_t rangeCount, const VkImageSubresourceRange *pRanges) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_CLEAR_COLOR_IMAGE); rb_u64(s, (uint64_t)image); rb_u32(s, (uint32_t)imageLayout);
    rb_write(s, pColor, sizeof(VkClearColorValue));
    rb_u32(s, rangeCount); rb_write(s, pRanges, rangeCount * sizeof(VkImageSubresourceRange));
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdClearDepthStencilImage(
        VkCommandBuffer commandBuffer, VkImage image, VkImageLayout imageLayout,
        const VkClearDepthStencilValue *pDepthStencil, uint32_t rangeCount, const VkImageSubresourceRange *pRanges) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_CLEAR_DEPTH_STENCIL_IMAGE); rb_u64(s, (uint64_t)image); rb_u32(s, (uint32_t)imageLayout);
    rb_write(s, pDepthStencil, sizeof(VkClearDepthStencilValue));
    rb_u32(s, rangeCount); rb_write(s, pRanges, rangeCount * sizeof(VkImageSubresourceRange));
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdClearAttachments(
        VkCommandBuffer commandBuffer, uint32_t attachmentCount, const VkClearAttachment *pAttachments,
        uint32_t rectCount, const VkClearRect *pRects) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_CLEAR_ATTACHMENTS); rb_u32(s, attachmentCount); rb_u32(s, rectCount);
    rb_write(s, pAttachments, attachmentCount * sizeof(VkClearAttachment));
    rb_write(s, pRects, rectCount * sizeof(VkClearRect));
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdFillBuffer(
        VkCommandBuffer commandBuffer, VkBuffer dstBuffer, VkDeviceSize dstOffset, VkDeviceSize size, uint32_t data) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_FILL_BUFFER); rb_u64(s, (uint64_t)dstBuffer); rb_u64(s, dstOffset); rb_u64(s, size); rb_u32(s, data);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdUpdateBuffer(
        VkCommandBuffer commandBuffer, VkBuffer dstBuffer, VkDeviceSize dstOffset, VkDeviceSize dataSize, const void *pData) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_UPDATE_BUFFER); rb_u64(s, (uint64_t)dstBuffer); rb_u64(s, dstOffset); rb_u64(s, dataSize);
    rb_write(s, pData, (size_t)dataSize);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdPipelineBarrier(
        VkCommandBuffer commandBuffer, VkPipelineStageFlags srcStageMask, VkPipelineStageFlags dstStageMask,
        VkDependencyFlags dependencyFlags, uint32_t memoryBarrierCount, const VkMemoryBarrier *pMemoryBarriers,
        uint32_t bufferMemoryBarrierCount, const VkBufferMemoryBarrier *pBufferMemoryBarriers,
        uint32_t imageMemoryBarrierCount, const VkImageMemoryBarrier *pImageMemoryBarriers) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_PIPELINE_BARRIER);
    rb_u32(s, srcStageMask); rb_u32(s, dstStageMask); rb_u32(s, dependencyFlags);
    rb_u32(s, memoryBarrierCount); rb_u32(s, bufferMemoryBarrierCount); rb_u32(s, imageMemoryBarrierCount);
    for (uint32_t i = 0; i < memoryBarrierCount; ++i) {
        rb_u32(s, pMemoryBarriers[i].srcAccessMask);
        rb_u32(s, pMemoryBarriers[i].dstAccessMask);
    }
    for (uint32_t i = 0; i < bufferMemoryBarrierCount; ++i) {
        rb_u32(s, pBufferMemoryBarriers[i].srcAccessMask);
        rb_u32(s, pBufferMemoryBarriers[i].dstAccessMask);
        rb_u32(s, pBufferMemoryBarriers[i].srcQueueFamilyIndex);
        rb_u32(s, pBufferMemoryBarriers[i].dstQueueFamilyIndex);
        rb_u64(s, (uint64_t)pBufferMemoryBarriers[i].buffer);
        rb_u64(s, pBufferMemoryBarriers[i].offset);
        rb_u64(s, pBufferMemoryBarriers[i].size);
    }
    for (uint32_t i = 0; i < imageMemoryBarrierCount; ++i) {
        rb_u32(s, pImageMemoryBarriers[i].srcAccessMask);
        rb_u32(s, pImageMemoryBarriers[i].dstAccessMask);
        rb_u32(s, (uint32_t)pImageMemoryBarriers[i].oldLayout);
        rb_u32(s, (uint32_t)pImageMemoryBarriers[i].newLayout);
        rb_u32(s, pImageMemoryBarriers[i].srcQueueFamilyIndex);
        rb_u32(s, pImageMemoryBarriers[i].dstQueueFamilyIndex);
        rb_u64(s, (uint64_t)pImageMemoryBarriers[i].image);
        rb_write(s, &pImageMemoryBarriers[i].subresourceRange, sizeof(VkImageSubresourceRange));
    }
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdPipelineBarrier2(
        VkCommandBuffer commandBuffer, const VkDependencyInfo *pDependencyInfo) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_PIPELINE_BARRIER2);
    rb_u32(s, pDependencyInfo->dependencyFlags);
    rb_u32(s, pDependencyInfo->memoryBarrierCount);
    rb_u32(s, pDependencyInfo->bufferMemoryBarrierCount);
    rb_u32(s, pDependencyInfo->imageMemoryBarrierCount);
    for (uint32_t i = 0; i < pDependencyInfo->memoryBarrierCount; ++i) {
        rb_u64(s, pDependencyInfo->pMemoryBarriers[i].srcStageMask);
        rb_u64(s, pDependencyInfo->pMemoryBarriers[i].srcAccessMask);
        rb_u64(s, pDependencyInfo->pMemoryBarriers[i].dstStageMask);
        rb_u64(s, pDependencyInfo->pMemoryBarriers[i].dstAccessMask);
    }
    for (uint32_t i = 0; i < pDependencyInfo->bufferMemoryBarrierCount; ++i) {
        rb_u64(s, pDependencyInfo->pBufferMemoryBarriers[i].srcStageMask);
        rb_u64(s, pDependencyInfo->pBufferMemoryBarriers[i].srcAccessMask);
        rb_u64(s, pDependencyInfo->pBufferMemoryBarriers[i].dstStageMask);
        rb_u64(s, pDependencyInfo->pBufferMemoryBarriers[i].dstAccessMask);
        rb_u32(s, pDependencyInfo->pBufferMemoryBarriers[i].srcQueueFamilyIndex);
        rb_u32(s, pDependencyInfo->pBufferMemoryBarriers[i].dstQueueFamilyIndex);
        rb_u64(s, (uint64_t)pDependencyInfo->pBufferMemoryBarriers[i].buffer);
        rb_u64(s, pDependencyInfo->pBufferMemoryBarriers[i].offset);
        rb_u64(s, pDependencyInfo->pBufferMemoryBarriers[i].size);
    }
    for (uint32_t i = 0; i < pDependencyInfo->imageMemoryBarrierCount; ++i) {
        rb_u64(s, pDependencyInfo->pImageMemoryBarriers[i].srcStageMask);
        rb_u64(s, pDependencyInfo->pImageMemoryBarriers[i].srcAccessMask);
        rb_u64(s, pDependencyInfo->pImageMemoryBarriers[i].dstStageMask);
        rb_u64(s, pDependencyInfo->pImageMemoryBarriers[i].dstAccessMask);
        rb_u32(s, (uint32_t)pDependencyInfo->pImageMemoryBarriers[i].oldLayout);
        rb_u32(s, (uint32_t)pDependencyInfo->pImageMemoryBarriers[i].newLayout);
        rb_u32(s, pDependencyInfo->pImageMemoryBarriers[i].srcQueueFamilyIndex);
        rb_u32(s, pDependencyInfo->pImageMemoryBarriers[i].dstQueueFamilyIndex);
        rb_u64(s, (uint64_t)pDependencyInfo->pImageMemoryBarriers[i].image);
        rb_write(s, &pDependencyInfo->pImageMemoryBarriers[i].subresourceRange, sizeof(VkImageSubresourceRange));
    }
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdSetEvent(VkCommandBuffer commandBuffer, VkEvent event, VkPipelineStageFlags stageMask) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_EVENT); rb_u64(s, (uint64_t)event); rb_u32(s, stageMask);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdResetEvent(VkCommandBuffer commandBuffer, VkEvent event, VkPipelineStageFlags stageMask) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_RESET_EVENT); rb_u64(s, (uint64_t)event); rb_u32(s, stageMask);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdBeginQuery(VkCommandBuffer commandBuffer, VkQueryPool queryPool, uint32_t query, VkQueryControlFlags flags) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BEGIN_QUERY); rb_u64(s, (uint64_t)queryPool); rb_u32(s, query); rb_u32(s, flags);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdEndQuery(VkCommandBuffer commandBuffer, VkQueryPool queryPool, uint32_t query) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_END_QUERY); rb_u64(s, (uint64_t)queryPool); rb_u32(s, query);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdResetQueryPool(VkCommandBuffer commandBuffer, VkQueryPool queryPool, uint32_t firstQuery, uint32_t queryCount) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_RESET_QUERY_POOL); rb_u64(s, (uint64_t)queryPool); rb_u32(s, firstQuery); rb_u32(s, queryCount);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdWriteTimestamp(VkCommandBuffer commandBuffer, VkPipelineStageFlagBits pipelineStage, VkQueryPool queryPool, uint32_t query) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_WRITE_TIMESTAMP); rb_u32(s, (uint32_t)pipelineStage); rb_u64(s, (uint64_t)queryPool); rb_u32(s, query);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdWriteTimestamp2(
        VkCommandBuffer commandBuffer, VkPipelineStageFlags2 stage, VkQueryPool queryPool, uint32_t query) {
    icd_CmdWriteTimestamp(commandBuffer, (VkPipelineStageFlagBits)(stage & 0xFFFFFFFFu), queryPool, query);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyQueryPoolResults(
        VkCommandBuffer commandBuffer, VkQueryPool queryPool, uint32_t firstQuery, uint32_t queryCount,
        VkBuffer dstBuffer, VkDeviceSize dstOffset, VkDeviceSize stride, VkQueryResultFlags flags) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_QUERY_POOL_RESULTS); rb_u64(s, (uint64_t)queryPool); rb_u32(s, firstQuery); rb_u32(s, queryCount);
    rb_u64(s, (uint64_t)dstBuffer); rb_u64(s, dstOffset); rb_u64(s, stride); rb_u32(s, flags);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdExecuteCommands(
        VkCommandBuffer commandBuffer, uint32_t commandBufferCount, const VkCommandBuffer *pCommandBuffers) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_EXECUTE_COMMANDS); rb_u32(s, commandBufferCount);
    for (uint32_t i = 0; i < commandBufferCount; ++i) rb_u64(s, ((IcdCmdBuf *)pCommandBuffers[i])->remote_id);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdBindTransformFeedbackBuffersEXT(
        VkCommandBuffer commandBuffer, uint32_t firstBinding, uint32_t bindingCount,
        const VkBuffer *pBuffers, const VkDeviceSize *pOffsets, const VkDeviceSize *pSizes) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BIND_XFB_BUFFERS); rb_u32(s, firstBinding); rb_u32(s, bindingCount); rb_u32(s, pSizes ? 1u : 0u);
    for (uint32_t i = 0; i < bindingCount; ++i) {
        rb_u64(s, (uint64_t)pBuffers[i]); rb_u64(s, pOffsets[i]);
        if (pSizes) rb_u64(s, pSizes[i]);
    }
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdBeginTransformFeedbackEXT(
        VkCommandBuffer commandBuffer, uint32_t firstCounterBuffer, uint32_t counterBufferCount,
        const VkBuffer *pCounterBuffers, const VkDeviceSize *pCounterBufferOffsets) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BEGIN_XFB); rb_u32(s, firstCounterBuffer); rb_u32(s, counterBufferCount);
    rb_u32(s, pCounterBuffers ? 1u : 0u); rb_u32(s, pCounterBufferOffsets ? 1u : 0u);
    for (uint32_t i = 0; i < counterBufferCount; ++i) {
        if (pCounterBuffers) rb_u64(s, (uint64_t)pCounterBuffers[i]);
        if (pCounterBufferOffsets) rb_u64(s, pCounterBufferOffsets[i]);
    }
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdEndTransformFeedbackEXT(
        VkCommandBuffer commandBuffer, uint32_t firstCounterBuffer, uint32_t counterBufferCount,
        const VkBuffer *pCounterBuffers, const VkDeviceSize *pCounterBufferOffsets) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_END_XFB); rb_u32(s, firstCounterBuffer); rb_u32(s, counterBufferCount);
    rb_u32(s, pCounterBuffers ? 1u : 0u); rb_u32(s, pCounterBufferOffsets ? 1u : 0u);
    for (uint32_t i = 0; i < counterBufferCount; ++i) {
        if (pCounterBuffers) rb_u64(s, (uint64_t)pCounterBuffers[i]);
        if (pCounterBufferOffsets) rb_u64(s, pCounterBufferOffsets[i]);
    }
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdBeginQueryIndexedEXT(
        VkCommandBuffer commandBuffer, VkQueryPool queryPool, uint32_t query, VkQueryControlFlags flags, uint32_t index) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BEGIN_QUERY_INDEXED); rb_u64(s, (uint64_t)queryPool); rb_u32(s, query); rb_u32(s, flags); rb_u32(s, index);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdEndQueryIndexedEXT(
        VkCommandBuffer commandBuffer, VkQueryPool queryPool, uint32_t query, uint32_t index) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_END_QUERY_INDEXED); rb_u64(s, (uint64_t)queryPool); rb_u32(s, query); rb_u32(s, index);
}
static VKAPI_ATTR void VKAPI_CALL icd_CmdDrawIndirectByteCountEXT(
        VkCommandBuffer commandBuffer, uint32_t instanceCount, uint32_t firstInstance,
        VkBuffer counterBuffer, VkDeviceSize counterBufferOffset, uint32_t counterOffset, uint32_t vertexStride) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW_INDIRECT_BYTE_COUNT); rb_u32(s, instanceCount); rb_u32(s, firstInstance);
    rb_u64(s, (uint64_t)counterBuffer); rb_u64(s, counterBufferOffset); rb_u32(s, counterOffset); rb_u32(s, vertexStride);
}
