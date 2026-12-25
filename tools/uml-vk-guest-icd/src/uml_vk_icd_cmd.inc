/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Included by uml_vk_guest_icd.c — local batched command-buffer recording (v1 + v2)
 * with transparent PRESENT_SRC_KHR -> TRANSFER_SRC_OPTIMAL layout sanitization for
 * headless Android Host VkDevice compatibility. */

static inline VkImageLayout icd_sanitize_layout(VkImageLayout lay) {
    if (lay == VK_IMAGE_LAYOUT_PRESENT_SRC_KHR ||
        lay == VK_IMAGE_LAYOUT_SHARED_PRESENT_KHR) {
        return VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    }
    return lay;
}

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
    if (cb->stream.oom) return VK_ERROR_OUT_OF_HOST_MEMORY;
    RemBuf req;
    rb_init(&req, cb->stream.len + 128u);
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
    if (cb->stream.len > 0u) rb_write(&req, cb->stream.data, cb->stream.len);
    VkResult vr = dev_batch_enqueue(cb->dev, OP_SUBMIT_COMMAND_STREAM, 0u, &req);
    rb_free(&req);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_ResetCommandBuffer(
        VkCommandBuffer commandBuffer, VkCommandBufferResetFlags flags) {
    IcdCmdBuf *cb = (IcdCmdBuf *)commandBuffer;
    if (!cb || !cb->dev) return VK_ERROR_DEVICE_LOST;
    rb_reset(&cb->stream);
    cb->recording = false;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, cb->dev->remote_id);
    rb_u64(&req, cb->remote_id);
    rb_u32(&req, flags);
    VkResult vr = dev_batch_enqueue(cb->dev, OP_RESET_COMMAND_BUFFER, 0u, &req);
    rb_free(&req);
    return vr;
}

static void emit_begin_render_pass_common(
        VkCommandBuffer commandBuffer, uint32_t cmd_op,
        const VkRenderPassBeginInfo *pRenderPassBegin, VkSubpassContents contents) {
    IcdCmdBuf *cb = (IcdCmdBuf *)commandBuffer;
    if (!cb || !pRenderPassBegin) return;
    RemBuf *s = &cb->stream;
    rb_u32(s, cmd_op);
    rb_u64(s, (uint64_t)pRenderPassBegin->renderPass);
    rb_u64(s, (uint64_t)pRenderPassBegin->framebuffer);
    rb_write(s, &pRenderPassBegin->renderArea, sizeof(VkRect2D));
    uint32_t cv_cnt = pRenderPassBegin->pClearValues ? pRenderPassBegin->clearValueCount : 0u;
    rb_u32(s, cv_cnt);
    rb_u32(s, (uint32_t)contents);
    const VkRenderPassAttachmentBeginInfo *abi = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pRenderPassBegin->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_RENDER_PASS_ATTACHMENT_BEGIN_INFO) {
            abi = (const VkRenderPassAttachmentBeginInfo *)p;
            break;
        }
    }
    rb_u32(s, abi ? 1u : 0u);
    if (cv_cnt > 0u) {
        rb_write(s, pRenderPassBegin->pClearValues, (size_t)cv_cnt * sizeof(VkClearValue));
    }
    if (abi) {
        rb_u32(s, abi->attachmentCount);
        for (uint32_t i = 0u; i < abi->attachmentCount; ++i) {
            rb_u64(s, (uint64_t)abi->pAttachments[i]);
        }
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBeginRenderPass(
        VkCommandBuffer commandBuffer, const VkRenderPassBeginInfo *pRenderPassBegin,
        VkSubpassContents contents) {
    emit_begin_render_pass_common(commandBuffer, CMD_BEGIN_RENDER_PASS, pRenderPassBegin, contents);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBeginRenderPass2(
        VkCommandBuffer commandBuffer, const VkRenderPassBeginInfo *pRenderPassBegin,
        const VkSubpassBeginInfo *pSubpassBeginInfo) {
    VkSubpassContents contents = pSubpassBeginInfo ? pSubpassBeginInfo->contents : VK_SUBPASS_CONTENTS_INLINE;
    emit_begin_render_pass_common(commandBuffer, CMD_BEGIN_RENDER_PASS2, pRenderPassBegin, contents);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdNextSubpass(VkCommandBuffer commandBuffer, VkSubpassContents contents) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_NEXT_SUBPASS);
    rb_u32(s, (uint32_t)contents);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdNextSubpass2(
        VkCommandBuffer commandBuffer, const VkSubpassBeginInfo *pSubpassBeginInfo,
        const VkSubpassEndInfo *pSubpassEndInfo) {
    (void)pSubpassEndInfo;
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_NEXT_SUBPASS2);
    rb_u32(s, (uint32_t)(pSubpassBeginInfo ? pSubpassBeginInfo->contents : VK_SUBPASS_CONTENTS_INLINE));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdEndRenderPass(VkCommandBuffer commandBuffer) {
    rb_u32(&((IcdCmdBuf *)commandBuffer)->stream, CMD_END_RENDER_PASS);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdEndRenderPass2(
        VkCommandBuffer commandBuffer, const VkSubpassEndInfo *pSubpassEndInfo) {
    (void)pSubpassEndInfo;
    rb_u32(&((IcdCmdBuf *)commandBuffer)->stream, CMD_END_RENDER_PASS2);
}

static void emit_rendering_attachment(RemBuf *s, const VkRenderingAttachmentInfo *a) {
    rb_u64(s, (uint64_t)a->imageView);
    rb_u32(s, (uint32_t)icd_sanitize_layout(a->imageLayout));
    rb_u32(s, (uint32_t)a->resolveMode);
    rb_u64(s, (uint64_t)a->resolveImageView);
    rb_u32(s, (uint32_t)icd_sanitize_layout(a->resolveImageLayout));
    rb_u32(s, (uint32_t)a->loadOp);
    rb_u32(s, (uint32_t)a->storeOp);
    rb_write(s, &a->clearValue, sizeof(VkClearValue));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBeginRendering(
        VkCommandBuffer commandBuffer, const VkRenderingInfo *pRenderingInfo) {
    if (!commandBuffer || !pRenderingInfo) return;
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BEGIN_RENDERING);
    rb_u32(s, pRenderingInfo->flags);
    rb_write(s, &pRenderingInfo->renderArea, sizeof(VkRect2D));
    rb_u32(s, pRenderingInfo->layerCount);
    rb_u32(s, pRenderingInfo->viewMask);
    uint32_t cc = pRenderingInfo->pColorAttachments ? pRenderingInfo->colorAttachmentCount : 0u;
    rb_u32(s, cc);
    rb_u32(s, pRenderingInfo->pDepthAttachment ? 1u : 0u);
    rb_u32(s, pRenderingInfo->pStencilAttachment ? 1u : 0u);
    for (uint32_t i = 0u; i < cc; ++i) {
        emit_rendering_attachment(s, &pRenderingInfo->pColorAttachments[i]);
    }
    if (pRenderingInfo->pDepthAttachment) {
        emit_rendering_attachment(s, pRenderingInfo->pDepthAttachment);
    }
    if (pRenderingInfo->pStencilAttachment) {
        emit_rendering_attachment(s, pRenderingInfo->pStencilAttachment);
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdEndRendering(VkCommandBuffer commandBuffer) {
    if (!commandBuffer) return;
    rb_u32(&((IcdCmdBuf *)commandBuffer)->stream, CMD_END_RENDERING);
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
    rb_u32(s, firstBinding);
    rb_u32(s, bindingCount);
    for (uint32_t i = 0u; i < bindingCount; ++i) {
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
    rb_u32(s, firstBinding);
    rb_u32(s, bindingCount);
    rb_u32(s, pSizes ? 1u : 0u);
    rb_u32(s, pStrides ? 1u : 0u);
    for (uint32_t i = 0u; i < bindingCount; ++i) {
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
    rb_u64(s, (uint64_t)buffer);
    rb_u64(s, offset);
    rb_u32(s, (uint32_t)indexType);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBindDescriptorSets(
        VkCommandBuffer commandBuffer, VkPipelineBindPoint pipelineBindPoint, VkPipelineLayout layout,
        uint32_t firstSet, uint32_t descriptorSetCount, const VkDescriptorSet *pDescriptorSets,
        uint32_t dynamicOffsetCount, const uint32_t *pDynamicOffsets) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BIND_DESC_SETS);
    rb_u32(s, (uint32_t)pipelineBindPoint);
    rb_u64(s, (uint64_t)layout);
    rb_u32(s, firstSet);
    rb_u32(s, descriptorSetCount);
    rb_u32(s, dynamicOffsetCount);
    for (uint32_t i = 0u; i < descriptorSetCount; ++i) rb_u64(s, (uint64_t)pDescriptorSets[i]);
    for (uint32_t i = 0u; i < dynamicOffsetCount; ++i) rb_u32(s, pDynamicOffsets[i]);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdPushConstants(
        VkCommandBuffer commandBuffer, VkPipelineLayout layout, VkShaderStageFlags stageFlags,
        uint32_t offset, uint32_t size, const void *pValues) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_PUSH_CONSTANTS);
    rb_u64(s, (uint64_t)layout);
    rb_u32(s, stageFlags);
    rb_u32(s, offset);
    rb_u32(s, size);
    rb_write(s, pValues, size);
}

static uint32_t desc_write_kind(VkDescriptorType t) {
    switch (t) {
    case VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK:
        return 0u;
    case VK_DESCRIPTOR_TYPE_SAMPLER:
    case VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER:
    case VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE:
    case VK_DESCRIPTOR_TYPE_STORAGE_IMAGE:
    case VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT:
        return 1u;
    case VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER:
    case VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER:
        return 3u;
    default:
        return 2u;
    }
}

/* Ignored fields may contain unrelated handles. The host translates every
 * non-null wire handle, so never ask it to look up an unused field. */
static VkDescriptorImageInfo descriptor_image(VkDescriptorType type, const void *src) {
    VkDescriptorImageInfo image;
    memset(&image, 0, sizeof(image));
    const uint8_t *p = src;
    if (type == VK_DESCRIPTOR_TYPE_SAMPLER || type == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
        memcpy(&image.sampler, p + offsetof(VkDescriptorImageInfo, sampler), sizeof(image.sampler));
    if (type != VK_DESCRIPTOR_TYPE_SAMPLER) {
        memcpy(&image.imageView, p + offsetof(VkDescriptorImageInfo, imageView), sizeof(image.imageView));
        memcpy(&image.imageLayout, p + offsetof(VkDescriptorImageInfo, imageLayout), sizeof(image.imageLayout));
        image.imageLayout = icd_sanitize_layout(image.imageLayout);
    }
    return image;
}

static bool serialize_desc_write(RemBuf *s, const VkWriteDescriptorSet *w, bool include_dst_set) {
    if (!s || !w) return false;
    uint32_t kind = desc_write_kind(w->descriptorType);
    if (kind == 0u) return false;
    if (w->descriptorCount > 0u) {
        if (kind == 1u && !w->pImageInfo) return false;
        if (kind == 2u && !w->pBufferInfo) return false;
        if (kind == 3u && !w->pTexelBufferView) return false;
    }
    if (include_dst_set) rb_u64(s, (uint64_t)w->dstSet);
    rb_u32(s, w->dstBinding);
    rb_u32(s, w->dstArrayElement);
    rb_u32(s, w->descriptorCount);
    rb_u32(s, (uint32_t)w->descriptorType);
    rb_u32(s, kind);
    if (kind == 1u) {
        for (uint32_t j = 0u; j < w->descriptorCount; ++j) {
            VkDescriptorImageInfo image = descriptor_image(w->descriptorType, &w->pImageInfo[j]);
            rb_u64(s, (uint64_t)image.sampler);
            rb_u64(s, (uint64_t)image.imageView);
            rb_u32(s, (uint32_t)image.imageLayout);
        }
    } else if (kind == 2u) {
        for (uint32_t j = 0u; j < w->descriptorCount; ++j) {
            rb_u64(s, (uint64_t)w->pBufferInfo[j].buffer);
            rb_u64(s, w->pBufferInfo[j].offset);
            rb_u64(s, w->pBufferInfo[j].range);
        }
    } else {
        for (uint32_t j = 0u; j < w->descriptorCount; ++j) rb_u64(s, (uint64_t)w->pTexelBufferView[j]);
    }
    return true;
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdPushDescriptorSetKHR(
        VkCommandBuffer commandBuffer, VkPipelineBindPoint pipelineBindPoint, VkPipelineLayout layout,
        uint32_t set, uint32_t descriptorWriteCount, const VkWriteDescriptorSet *pDescriptorWrites) {
    IcdCmdBuf *cb = (IcdCmdBuf *)commandBuffer;
    if (!cb || !cb->dev || (descriptorWriteCount > 0u && !pDescriptorWrites)) return;
    RemBuf *s = &cb->stream;
    rb_u32(s, CMD_PUSH_DESC_SET);
    rb_u32(s, (uint32_t)pipelineBindPoint);
    rb_u64(s, (uint64_t)layout);
    rb_u32(s, set);
    rb_u32(s, descriptorWriteCount);
    for (uint32_t i = 0u; i < descriptorWriteCount; ++i) {
        if (!serialize_desc_write(s, &pDescriptorWrites[i], false)) {
            atomic_store(&cb->dev->descriptor_failed, true);
            icd_record_first_fail(cb->dev, "push_desc", "serialize", 0u, VK_ERROR_FEATURE_NOT_PRESENT);
            return;
        }
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetViewport(
        VkCommandBuffer commandBuffer, uint32_t firstViewport, uint32_t viewportCount, const VkViewport *pViewports) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_VIEWPORT);
    rb_u32(s, firstViewport);
    rb_u32(s, viewportCount);
    if (viewportCount > 0u) rb_write(s, pViewports, (size_t)viewportCount * sizeof(VkViewport));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetScissor(
        VkCommandBuffer commandBuffer, uint32_t firstScissor, uint32_t scissorCount, const VkRect2D *pScissors) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_SCISSOR);
    rb_u32(s, firstScissor);
    rb_u32(s, scissorCount);
    if (scissorCount > 0u) rb_write(s, pScissors, (size_t)scissorCount * sizeof(VkRect2D));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetLineWidth(VkCommandBuffer commandBuffer, float lineWidth) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_LINE_WIDTH);
    rb_f32(s, lineWidth);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDepthBias(
        VkCommandBuffer commandBuffer, float depthBiasConstantFactor, float depthBiasClamp, float depthBiasSlopeFactor) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_DEPTH_BIAS);
    rb_f32(s, depthBiasConstantFactor);
    rb_f32(s, depthBiasClamp);
    rb_f32(s, depthBiasSlopeFactor);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetBlendConstants(VkCommandBuffer commandBuffer, const float blendConstants[4]) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_BLEND_CONSTANTS);
    rb_write(s, blendConstants, 4u * sizeof(float));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDepthBounds(
        VkCommandBuffer commandBuffer, float minDepthBounds, float maxDepthBounds) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_DEPTH_BOUNDS);
    rb_f32(s, minDepthBounds);
    rb_f32(s, maxDepthBounds);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetStencilCompareMask(
        VkCommandBuffer commandBuffer, VkStencilFaceFlags faceMask, uint32_t compareMask) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_STENCIL_COMPARE_MASK);
    rb_u32(s, faceMask);
    rb_u32(s, compareMask);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetStencilWriteMask(
        VkCommandBuffer commandBuffer, VkStencilFaceFlags faceMask, uint32_t writeMask) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_STENCIL_WRITE_MASK);
    rb_u32(s, faceMask);
    rb_u32(s, writeMask);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetStencilReference(
        VkCommandBuffer commandBuffer, VkStencilFaceFlags faceMask, uint32_t reference) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_STENCIL_REFERENCE);
    rb_u32(s, faceMask);
    rb_u32(s, reference);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetCullMode(VkCommandBuffer commandBuffer, VkCullModeFlags cullMode) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_CULL_MODE);
    rb_u32(s, cullMode);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetFrontFace(VkCommandBuffer commandBuffer, VkFrontFace frontFace) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_FRONT_FACE);
    rb_u32(s, (uint32_t)frontFace);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetPrimitiveTopology(
        VkCommandBuffer commandBuffer, VkPrimitiveTopology primitiveTopology) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_PRIMITIVE_TOPOLOGY);
    rb_u32(s, (uint32_t)primitiveTopology);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetViewportWithCount(
        VkCommandBuffer commandBuffer, uint32_t viewportCount, const VkViewport *pViewports) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_VIEWPORT_WITH_COUNT);
    rb_u32(s, viewportCount);
    if (viewportCount > 0u) rb_write(s, pViewports, (size_t)viewportCount * sizeof(VkViewport));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetScissorWithCount(
        VkCommandBuffer commandBuffer, uint32_t scissorCount, const VkRect2D *pScissors) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_SCISSOR_WITH_COUNT);
    rb_u32(s, scissorCount);
    if (scissorCount > 0u) rb_write(s, pScissors, (size_t)scissorCount * sizeof(VkRect2D));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDepthTestEnable(
        VkCommandBuffer commandBuffer, VkBool32 depthTestEnable) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_DEPTH_TEST_ENABLE);
    rb_u32(s, depthTestEnable);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDepthWriteEnable(
        VkCommandBuffer commandBuffer, VkBool32 depthWriteEnable) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_DEPTH_WRITE_ENABLE);
    rb_u32(s, depthWriteEnable);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDepthCompareOp(
        VkCommandBuffer commandBuffer, VkCompareOp depthCompareOp) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_DEPTH_COMPARE_OP);
    rb_u32(s, (uint32_t)depthCompareOp);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDepthBoundsTestEnable(
        VkCommandBuffer commandBuffer, VkBool32 depthBoundsTestEnable) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_DEPTH_BOUNDS_TEST_ENABLE);
    rb_u32(s, depthBoundsTestEnable);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetStencilTestEnable(
        VkCommandBuffer commandBuffer, VkBool32 stencilTestEnable) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_STENCIL_TEST_ENABLE);
    rb_u32(s, stencilTestEnable);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetStencilOp(
        VkCommandBuffer commandBuffer, VkStencilFaceFlags faceMask, VkStencilOp failOp,
        VkStencilOp passOp, VkStencilOp depthFailOp, VkCompareOp compareOp) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_STENCIL_OP);
    rb_u32(s, faceMask);
    rb_u32(s, (uint32_t)failOp);
    rb_u32(s, (uint32_t)passOp);
    rb_u32(s, (uint32_t)depthFailOp);
    rb_u32(s, (uint32_t)compareOp);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetLineStipple(
        VkCommandBuffer commandBuffer, uint32_t lineStippleFactor, uint16_t lineStipplePattern) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_LINE_STIPPLE);
    rb_u32(s, lineStippleFactor);
    rb_u32(s, (uint32_t)lineStipplePattern);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetSampleLocationsEXT(
        VkCommandBuffer commandBuffer, const VkSampleLocationsInfoEXT *pInfo) {
    if (!pInfo) return;
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_SAMPLE_LOCATIONS);
    rb_u32(s, (uint32_t)pInfo->sampleLocationsPerPixel);
    rb_write(s, &pInfo->sampleLocationGridSize, sizeof(VkExtent2D));
    rb_u32(s, pInfo->sampleLocationsCount);
    if (pInfo->sampleLocationsCount > 0u && pInfo->pSampleLocations) {
        rb_write(s, pInfo->pSampleLocations, (size_t)pInfo->sampleLocationsCount * sizeof(VkSampleLocationEXT));
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetDeviceMask(VkCommandBuffer commandBuffer, uint32_t deviceMask) {
    (void)commandBuffer;
    (void)deviceMask;
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetFragmentShadingRateKHR(
        VkCommandBuffer commandBuffer, const VkExtent2D *pFragmentSize,
        const VkFragmentShadingRateCombinerOpKHR combinerOps[2]) {
    (void)commandBuffer;
    (void)pFragmentSize;
    (void)combinerOps;
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdDraw(
        VkCommandBuffer commandBuffer, uint32_t vertexCount, uint32_t instanceCount,
        uint32_t firstVertex, uint32_t firstInstance) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW);
    rb_u32(s, vertexCount);
    rb_u32(s, instanceCount);
    rb_u32(s, firstVertex);
    rb_u32(s, firstInstance);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdDrawIndexed(
        VkCommandBuffer commandBuffer, uint32_t indexCount, uint32_t instanceCount,
        uint32_t firstIndex, int32_t vertexOffset, uint32_t firstInstance) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW_INDEXED);
    rb_u32(s, indexCount);
    rb_u32(s, instanceCount);
    rb_u32(s, firstIndex);
    rb_i32(s, vertexOffset);
    rb_u32(s, firstInstance);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdDrawIndirect(
        VkCommandBuffer commandBuffer, VkBuffer buffer, VkDeviceSize offset, uint32_t drawCount, uint32_t stride) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW_INDIRECT);
    rb_u64(s, (uint64_t)buffer);
    rb_u64(s, offset);
    rb_u32(s, drawCount);
    rb_u32(s, stride);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdDrawIndexedIndirect(
        VkCommandBuffer commandBuffer, VkBuffer buffer, VkDeviceSize offset, uint32_t drawCount, uint32_t stride) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW_INDEXED_INDIRECT);
    rb_u64(s, (uint64_t)buffer);
    rb_u64(s, offset);
    rb_u32(s, drawCount);
    rb_u32(s, stride);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdDrawIndirectCount(
        VkCommandBuffer commandBuffer, VkBuffer buffer, VkDeviceSize offset,
        VkBuffer countBuffer, VkDeviceSize countBufferOffset, uint32_t maxDrawCount, uint32_t stride) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW_INDIRECT_COUNT);
    rb_u64(s, (uint64_t)buffer);
    rb_u64(s, offset);
    rb_u64(s, (uint64_t)countBuffer);
    rb_u64(s, countBufferOffset);
    rb_u32(s, maxDrawCount);
    rb_u32(s, stride);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdDrawIndexedIndirectCount(
        VkCommandBuffer commandBuffer, VkBuffer buffer, VkDeviceSize offset,
        VkBuffer countBuffer, VkDeviceSize countBufferOffset, uint32_t maxDrawCount, uint32_t stride) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW_INDEXED_INDIRECT_COUNT);
    rb_u64(s, (uint64_t)buffer);
    rb_u64(s, offset);
    rb_u64(s, (uint64_t)countBuffer);
    rb_u64(s, countBufferOffset);
    rb_u32(s, maxDrawCount);
    rb_u32(s, stride);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdDispatch(
        VkCommandBuffer commandBuffer, uint32_t groupCountX, uint32_t groupCountY, uint32_t groupCountZ) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DISPATCH);
    rb_u32(s, groupCountX);
    rb_u32(s, groupCountY);
    rb_u32(s, groupCountZ);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdDispatchBase(
        VkCommandBuffer commandBuffer, uint32_t bx, uint32_t by, uint32_t bz,
        uint32_t x, uint32_t y, uint32_t z) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DISPATCH_BASE);
    rb_u32(s, bx);
    rb_u32(s, by);
    rb_u32(s, bz);
    rb_u32(s, x);
    rb_u32(s, y);
    rb_u32(s, z);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdDispatchIndirect(
        VkCommandBuffer commandBuffer, VkBuffer buffer, VkDeviceSize offset) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DISPATCH_INDIRECT);
    rb_u64(s, (uint64_t)buffer);
    rb_u64(s, offset);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyBuffer(
        VkCommandBuffer commandBuffer, VkBuffer srcBuffer, VkBuffer dstBuffer,
        uint32_t regionCount, const VkBufferCopy *pRegions) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_BUFFER);
    rb_u64(s, (uint64_t)srcBuffer);
    rb_u64(s, (uint64_t)dstBuffer);
    rb_u32(s, regionCount);
    if (regionCount > 0u) rb_write(s, pRegions, (size_t)regionCount * sizeof(VkBufferCopy));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyBuffer2(
        VkCommandBuffer commandBuffer, const VkCopyBufferInfo2 *pInfo) {
    if (!commandBuffer || !pInfo) return;
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_BUFFER2);
    rb_u64(s, (uint64_t)pInfo->srcBuffer);
    rb_u64(s, (uint64_t)pInfo->dstBuffer);
    rb_u32(s, pInfo->regionCount);
    for (uint32_t i = 0u; i < pInfo->regionCount; ++i) {
        rb_u64(s, pInfo->pRegions[i].srcOffset);
        rb_u64(s, pInfo->pRegions[i].dstOffset);
        rb_u64(s, pInfo->pRegions[i].size);
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyImage(
        VkCommandBuffer commandBuffer, VkImage srcImage, VkImageLayout srcImageLayout,
        VkImage dstImage, VkImageLayout dstImageLayout, uint32_t regionCount, const VkImageCopy *pRegions) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_IMAGE);
    rb_u64(s, (uint64_t)srcImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(srcImageLayout));
    rb_u64(s, (uint64_t)dstImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(dstImageLayout));
    rb_u32(s, regionCount);
    if (regionCount > 0u) rb_write(s, pRegions, (size_t)regionCount * sizeof(VkImageCopy));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyImage2(
        VkCommandBuffer commandBuffer, const VkCopyImageInfo2 *pInfo) {
    if (!commandBuffer || !pInfo) return;
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_IMAGE2);
    rb_u64(s, (uint64_t)pInfo->srcImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(pInfo->srcImageLayout));
    rb_u64(s, (uint64_t)pInfo->dstImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(pInfo->dstImageLayout));
    rb_u32(s, pInfo->regionCount);
    for (uint32_t i = 0u; i < pInfo->regionCount; ++i) {
        VkImageCopy reg = {
            .srcSubresource = pInfo->pRegions[i].srcSubresource,
            .srcOffset = pInfo->pRegions[i].srcOffset,
            .dstSubresource = pInfo->pRegions[i].dstSubresource,
            .dstOffset = pInfo->pRegions[i].dstOffset,
            .extent = pInfo->pRegions[i].extent,
        };
        rb_write(s, &reg, sizeof(reg));
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBlitImage(
        VkCommandBuffer commandBuffer, VkImage srcImage, VkImageLayout srcImageLayout,
        VkImage dstImage, VkImageLayout dstImageLayout,
        uint32_t regionCount, const VkImageBlit *pRegions, VkFilter filter) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BLIT_IMAGE);
    rb_u64(s, (uint64_t)srcImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(srcImageLayout));
    rb_u64(s, (uint64_t)dstImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(dstImageLayout));
    rb_u32(s, regionCount);
    rb_u32(s, (uint32_t)filter);
    if (regionCount > 0u) rb_write(s, pRegions, (size_t)regionCount * sizeof(VkImageBlit));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBlitImage2(
        VkCommandBuffer commandBuffer, const VkBlitImageInfo2 *pInfo) {
    if (!commandBuffer || !pInfo) return;
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BLIT_IMAGE2);
    rb_u64(s, (uint64_t)pInfo->srcImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(pInfo->srcImageLayout));
    rb_u64(s, (uint64_t)pInfo->dstImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(pInfo->dstImageLayout));
    rb_u32(s, pInfo->regionCount);
    rb_u32(s, (uint32_t)pInfo->filter);
    for (uint32_t i = 0u; i < pInfo->regionCount; ++i) {
        VkImageBlit reg;
        reg.srcSubresource = pInfo->pRegions[i].srcSubresource;
        reg.srcOffsets[0] = pInfo->pRegions[i].srcOffsets[0];
        reg.srcOffsets[1] = pInfo->pRegions[i].srcOffsets[1];
        reg.dstSubresource = pInfo->pRegions[i].dstSubresource;
        reg.dstOffsets[0] = pInfo->pRegions[i].dstOffsets[0];
        reg.dstOffsets[1] = pInfo->pRegions[i].dstOffsets[1];
        rb_write(s, &reg, sizeof(reg));
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyBufferToImage(
        VkCommandBuffer commandBuffer, VkBuffer srcBuffer, VkImage dstImage, VkImageLayout dstImageLayout,
        uint32_t regionCount, const VkBufferImageCopy *pRegions) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_BUFFER_TO_IMAGE);
    rb_u64(s, (uint64_t)srcBuffer);
    rb_u64(s, (uint64_t)dstImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(dstImageLayout));
    rb_u32(s, regionCount);
    if (regionCount > 0u) rb_write(s, pRegions, (size_t)regionCount * sizeof(VkBufferImageCopy));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyBufferToImage2(
        VkCommandBuffer commandBuffer, const VkCopyBufferToImageInfo2 *pInfo) {
    if (!commandBuffer || !pInfo) return;
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_BUFFER_TO_IMAGE2);
    rb_u64(s, (uint64_t)pInfo->srcBuffer);
    rb_u64(s, (uint64_t)pInfo->dstImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(pInfo->dstImageLayout));
    rb_u32(s, pInfo->regionCount);
    for (uint32_t i = 0u; i < pInfo->regionCount; ++i) {
        VkBufferImageCopy reg = {
            .bufferOffset = pInfo->pRegions[i].bufferOffset,
            .bufferRowLength = pInfo->pRegions[i].bufferRowLength,
            .bufferImageHeight = pInfo->pRegions[i].bufferImageHeight,
            .imageSubresource = pInfo->pRegions[i].imageSubresource,
            .imageOffset = pInfo->pRegions[i].imageOffset,
            .imageExtent = pInfo->pRegions[i].imageExtent,
        };
        rb_write(s, &reg, sizeof(reg));
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyImageToBuffer(
        VkCommandBuffer commandBuffer, VkImage srcImage, VkImageLayout srcImageLayout,
        VkBuffer dstBuffer, uint32_t regionCount, const VkBufferImageCopy *pRegions) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_IMAGE_TO_BUFFER);
    rb_u64(s, (uint64_t)srcImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(srcImageLayout));
    rb_u64(s, (uint64_t)dstBuffer);
    rb_u32(s, regionCount);
    if (regionCount > 0u) rb_write(s, pRegions, (size_t)regionCount * sizeof(VkBufferImageCopy));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyImageToBuffer2(
        VkCommandBuffer commandBuffer, const VkCopyImageToBufferInfo2 *pInfo) {
    if (!commandBuffer || !pInfo) return;
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_IMAGE_TO_BUFFER2);
    rb_u64(s, (uint64_t)pInfo->srcImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(pInfo->srcImageLayout));
    rb_u64(s, (uint64_t)pInfo->dstBuffer);
    rb_u32(s, pInfo->regionCount);
    for (uint32_t i = 0u; i < pInfo->regionCount; ++i) {
        VkBufferImageCopy reg = {
            .bufferOffset = pInfo->pRegions[i].bufferOffset,
            .bufferRowLength = pInfo->pRegions[i].bufferRowLength,
            .bufferImageHeight = pInfo->pRegions[i].bufferImageHeight,
            .imageSubresource = pInfo->pRegions[i].imageSubresource,
            .imageOffset = pInfo->pRegions[i].imageOffset,
            .imageExtent = pInfo->pRegions[i].imageExtent,
        };
        rb_write(s, &reg, sizeof(reg));
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdResolveImage(
        VkCommandBuffer commandBuffer, VkImage srcImage, VkImageLayout srcImageLayout,
        VkImage dstImage, VkImageLayout dstImageLayout, uint32_t regionCount, const VkImageResolve *pRegions) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_RESOLVE_IMAGE);
    rb_u64(s, (uint64_t)srcImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(srcImageLayout));
    rb_u64(s, (uint64_t)dstImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(dstImageLayout));
    rb_u32(s, regionCount);
    if (regionCount > 0u) rb_write(s, pRegions, (size_t)regionCount * sizeof(VkImageResolve));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdResolveImage2(
        VkCommandBuffer commandBuffer, const VkResolveImageInfo2 *pInfo) {
    if (!commandBuffer || !pInfo) return;
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_RESOLVE_IMAGE2);
    rb_u64(s, (uint64_t)pInfo->srcImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(pInfo->srcImageLayout));
    rb_u64(s, (uint64_t)pInfo->dstImage);
    rb_u32(s, (uint32_t)icd_sanitize_layout(pInfo->dstImageLayout));
    rb_u32(s, pInfo->regionCount);
    for (uint32_t i = 0u; i < pInfo->regionCount; ++i) {
        VkImageResolve reg = {
            .srcSubresource = pInfo->pRegions[i].srcSubresource,
            .srcOffset = pInfo->pRegions[i].srcOffset,
            .dstSubresource = pInfo->pRegions[i].dstSubresource,
            .dstOffset = pInfo->pRegions[i].dstOffset,
            .extent = pInfo->pRegions[i].extent,
        };
        rb_write(s, &reg, sizeof(reg));
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdClearColorImage(
        VkCommandBuffer commandBuffer, VkImage image, VkImageLayout imageLayout,
        const VkClearColorValue *pColor, uint32_t rangeCount, const VkImageSubresourceRange *pRanges) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_CLEAR_COLOR_IMAGE);
    rb_u64(s, (uint64_t)image);
    rb_u32(s, (uint32_t)icd_sanitize_layout(imageLayout));
    rb_write(s, pColor, sizeof(VkClearColorValue));
    rb_u32(s, rangeCount);
    if (rangeCount > 0u) rb_write(s, pRanges, (size_t)rangeCount * sizeof(VkImageSubresourceRange));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdClearDepthStencilImage(
        VkCommandBuffer commandBuffer, VkImage image, VkImageLayout imageLayout,
        const VkClearDepthStencilValue *pDepthStencil, uint32_t rangeCount, const VkImageSubresourceRange *pRanges) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_CLEAR_DEPTH_STENCIL_IMAGE);
    rb_u64(s, (uint64_t)image);
    rb_u32(s, (uint32_t)icd_sanitize_layout(imageLayout));
    rb_write(s, pDepthStencil, sizeof(VkClearDepthStencilValue));
    rb_u32(s, rangeCount);
    if (rangeCount > 0u) rb_write(s, pRanges, (size_t)rangeCount * sizeof(VkImageSubresourceRange));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdClearAttachments(
        VkCommandBuffer commandBuffer, uint32_t attachmentCount, const VkClearAttachment *pAttachments,
        uint32_t rectCount, const VkClearRect *pRects) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_CLEAR_ATTACHMENTS);
    rb_u32(s, attachmentCount);
    rb_u32(s, rectCount);
    if (attachmentCount > 0u) rb_write(s, pAttachments, (size_t)attachmentCount * sizeof(VkClearAttachment));
    if (rectCount > 0u) rb_write(s, pRects, (size_t)rectCount * sizeof(VkClearRect));
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdFillBuffer(
        VkCommandBuffer commandBuffer, VkBuffer dstBuffer, VkDeviceSize dstOffset, VkDeviceSize size, uint32_t data) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_FILL_BUFFER);
    rb_u64(s, (uint64_t)dstBuffer);
    rb_u64(s, dstOffset);
    rb_u64(s, size);
    rb_u32(s, data);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdUpdateBuffer(
        VkCommandBuffer commandBuffer, VkBuffer dstBuffer, VkDeviceSize dstOffset,
        VkDeviceSize dataSize, const void *pData) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_UPDATE_BUFFER);
    rb_u64(s, (uint64_t)dstBuffer);
    rb_u64(s, dstOffset);
    rb_u64(s, dataSize);
    if (dataSize > 0u) rb_write(s, pData, (size_t)dataSize);
}

static void emit_dep_info_body(RemBuf *s, const VkDependencyInfo *di) {
    rb_u32(s, di->dependencyFlags);
    rb_u32(s, di->memoryBarrierCount);
    rb_u32(s, di->bufferMemoryBarrierCount);
    rb_u32(s, di->imageMemoryBarrierCount);
    for (uint32_t i = 0u; i < di->memoryBarrierCount; ++i) {
        rb_u64(s, di->pMemoryBarriers[i].srcStageMask);
        rb_u64(s, di->pMemoryBarriers[i].srcAccessMask);
        rb_u64(s, di->pMemoryBarriers[i].dstStageMask);
        rb_u64(s, di->pMemoryBarriers[i].dstAccessMask);
    }
    for (uint32_t i = 0u; i < di->bufferMemoryBarrierCount; ++i) {
        rb_u64(s, di->pBufferMemoryBarriers[i].srcStageMask);
        rb_u64(s, di->pBufferMemoryBarriers[i].srcAccessMask);
        rb_u64(s, di->pBufferMemoryBarriers[i].dstStageMask);
        rb_u64(s, di->pBufferMemoryBarriers[i].dstAccessMask);
        rb_u32(s, di->pBufferMemoryBarriers[i].srcQueueFamilyIndex);
        rb_u32(s, di->pBufferMemoryBarriers[i].dstQueueFamilyIndex);
        rb_u64(s, (uint64_t)di->pBufferMemoryBarriers[i].buffer);
        rb_u64(s, di->pBufferMemoryBarriers[i].offset);
        rb_u64(s, di->pBufferMemoryBarriers[i].size);
    }
    for (uint32_t i = 0u; i < di->imageMemoryBarrierCount; ++i) {
        rb_u64(s, di->pImageMemoryBarriers[i].srcStageMask);
        rb_u64(s, di->pImageMemoryBarriers[i].srcAccessMask);
        rb_u64(s, di->pImageMemoryBarriers[i].dstStageMask);
        rb_u64(s, di->pImageMemoryBarriers[i].dstAccessMask);
        rb_u32(s, (uint32_t)icd_sanitize_layout(di->pImageMemoryBarriers[i].oldLayout));
        rb_u32(s, (uint32_t)icd_sanitize_layout(di->pImageMemoryBarriers[i].newLayout));
        rb_u32(s, di->pImageMemoryBarriers[i].srcQueueFamilyIndex);
        rb_u32(s, di->pImageMemoryBarriers[i].dstQueueFamilyIndex);
        rb_u64(s, (uint64_t)di->pImageMemoryBarriers[i].image);
        rb_write(s, &di->pImageMemoryBarriers[i].subresourceRange, sizeof(VkImageSubresourceRange));
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdPipelineBarrier(
        VkCommandBuffer commandBuffer, VkPipelineStageFlags srcStageMask, VkPipelineStageFlags dstStageMask,
        VkDependencyFlags dependencyFlags, uint32_t memoryBarrierCount, const VkMemoryBarrier *pMemoryBarriers,
        uint32_t bufferMemoryBarrierCount, const VkBufferMemoryBarrier *pBufferMemoryBarriers,
        uint32_t imageMemoryBarrierCount, const VkImageMemoryBarrier *pImageMemoryBarriers) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_PIPELINE_BARRIER);
    rb_u32(s, srcStageMask);
    rb_u32(s, dstStageMask);
    rb_u32(s, dependencyFlags);
    rb_u32(s, memoryBarrierCount);
    rb_u32(s, bufferMemoryBarrierCount);
    rb_u32(s, imageMemoryBarrierCount);
    for (uint32_t i = 0u; i < memoryBarrierCount; ++i) {
        rb_u32(s, pMemoryBarriers[i].srcAccessMask);
        rb_u32(s, pMemoryBarriers[i].dstAccessMask);
    }
    for (uint32_t i = 0u; i < bufferMemoryBarrierCount; ++i) {
        rb_u32(s, pBufferMemoryBarriers[i].srcAccessMask);
        rb_u32(s, pBufferMemoryBarriers[i].dstAccessMask);
        rb_u32(s, pBufferMemoryBarriers[i].srcQueueFamilyIndex);
        rb_u32(s, pBufferMemoryBarriers[i].dstQueueFamilyIndex);
        rb_u64(s, (uint64_t)pBufferMemoryBarriers[i].buffer);
        rb_u64(s, pBufferMemoryBarriers[i].offset);
        rb_u64(s, pBufferMemoryBarriers[i].size);
    }
    for (uint32_t i = 0u; i < imageMemoryBarrierCount; ++i) {
        rb_u32(s, pImageMemoryBarriers[i].srcAccessMask);
        rb_u32(s, pImageMemoryBarriers[i].dstAccessMask);
        rb_u32(s, (uint32_t)icd_sanitize_layout(pImageMemoryBarriers[i].oldLayout));
        rb_u32(s, (uint32_t)icd_sanitize_layout(pImageMemoryBarriers[i].newLayout));
        rb_u32(s, pImageMemoryBarriers[i].srcQueueFamilyIndex);
        rb_u32(s, pImageMemoryBarriers[i].dstQueueFamilyIndex);
        rb_u64(s, (uint64_t)pImageMemoryBarriers[i].image);
        rb_write(s, &pImageMemoryBarriers[i].subresourceRange, sizeof(VkImageSubresourceRange));
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdPipelineBarrier2(
        VkCommandBuffer commandBuffer, const VkDependencyInfo *pDependencyInfo) {
    if (!commandBuffer || !pDependencyInfo) return;
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_PIPELINE_BARRIER2);
    emit_dep_info_body(s, pDependencyInfo);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetEvent(
        VkCommandBuffer commandBuffer, VkEvent event, VkPipelineStageFlags stageMask) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_EVENT);
    rb_u64(s, (uint64_t)event);
    rb_u32(s, stageMask);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdSetEvent2(
        VkCommandBuffer commandBuffer, VkEvent event, const VkDependencyInfo *pDependencyInfo) {
    if (!commandBuffer || !pDependencyInfo) return;
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_SET_EVENT2);
    rb_u64(s, (uint64_t)event);
    emit_dep_info_body(s, pDependencyInfo);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdResetEvent(
        VkCommandBuffer commandBuffer, VkEvent event, VkPipelineStageFlags stageMask) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_RESET_EVENT);
    rb_u64(s, (uint64_t)event);
    rb_u32(s, stageMask);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdResetEvent2(
        VkCommandBuffer commandBuffer, VkEvent event, VkPipelineStageFlags2 stageMask) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_RESET_EVENT2);
    rb_u64(s, (uint64_t)event);
    rb_u64(s, stageMask);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdWaitEvents(
        VkCommandBuffer commandBuffer, uint32_t eventCount, const VkEvent *pEvents,
        VkPipelineStageFlags srcStageMask, VkPipelineStageFlags dstStageMask,
        uint32_t memoryBarrierCount, const VkMemoryBarrier *pMemoryBarriers,
        uint32_t bufferMemoryBarrierCount, const VkBufferMemoryBarrier *pBufferMemoryBarriers,
        uint32_t imageMemoryBarrierCount, const VkImageMemoryBarrier *pImageMemoryBarriers) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_WAIT_EVENTS);
    rb_u32(s, eventCount);
    rb_u32(s, srcStageMask);
    rb_u32(s, dstStageMask);
    rb_u32(s, memoryBarrierCount);
    rb_u32(s, bufferMemoryBarrierCount);
    rb_u32(s, imageMemoryBarrierCount);
    for (uint32_t i = 0u; i < eventCount; ++i) rb_u64(s, (uint64_t)pEvents[i]);
    for (uint32_t i = 0u; i < memoryBarrierCount; ++i) {
        rb_u32(s, pMemoryBarriers[i].srcAccessMask);
        rb_u32(s, pMemoryBarriers[i].dstAccessMask);
    }
    for (uint32_t i = 0u; i < bufferMemoryBarrierCount; ++i) {
        rb_u32(s, pBufferMemoryBarriers[i].srcAccessMask);
        rb_u32(s, pBufferMemoryBarriers[i].dstAccessMask);
        rb_u32(s, pBufferMemoryBarriers[i].srcQueueFamilyIndex);
        rb_u32(s, pBufferMemoryBarriers[i].dstQueueFamilyIndex);
        rb_u64(s, (uint64_t)pBufferMemoryBarriers[i].buffer);
        rb_u64(s, pBufferMemoryBarriers[i].offset);
        rb_u64(s, pBufferMemoryBarriers[i].size);
    }
    for (uint32_t i = 0u; i < imageMemoryBarrierCount; ++i) {
        rb_u32(s, pImageMemoryBarriers[i].srcAccessMask);
        rb_u32(s, pImageMemoryBarriers[i].dstAccessMask);
        rb_u32(s, (uint32_t)icd_sanitize_layout(pImageMemoryBarriers[i].oldLayout));
        rb_u32(s, (uint32_t)icd_sanitize_layout(pImageMemoryBarriers[i].newLayout));
        rb_u32(s, pImageMemoryBarriers[i].srcQueueFamilyIndex);
        rb_u32(s, pImageMemoryBarriers[i].dstQueueFamilyIndex);
        rb_u64(s, (uint64_t)pImageMemoryBarriers[i].image);
        rb_write(s, &pImageMemoryBarriers[i].subresourceRange, sizeof(VkImageSubresourceRange));
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdWaitEvents2(
        VkCommandBuffer commandBuffer, uint32_t eventCount, const VkEvent *pEvents,
        const VkDependencyInfo *pDependencyInfos) {
    if (!commandBuffer || eventCount == 0u || !pEvents || !pDependencyInfos) return;
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_WAIT_EVENTS2);
    rb_u32(s, eventCount);
    for (uint32_t i = 0u; i < eventCount; ++i) rb_u64(s, (uint64_t)pEvents[i]);
    for (uint32_t i = 0u; i < eventCount; ++i) emit_dep_info_body(s, &pDependencyInfos[i]);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBeginQuery(
        VkCommandBuffer commandBuffer, VkQueryPool queryPool, uint32_t query, VkQueryControlFlags flags) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BEGIN_QUERY);
    rb_u64(s, (uint64_t)queryPool);
    rb_u32(s, query);
    rb_u32(s, flags);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdEndQuery(
        VkCommandBuffer commandBuffer, VkQueryPool queryPool, uint32_t query) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_END_QUERY);
    rb_u64(s, (uint64_t)queryPool);
    rb_u32(s, query);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdResetQueryPool(
        VkCommandBuffer commandBuffer, VkQueryPool queryPool, uint32_t firstQuery, uint32_t queryCount) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_RESET_QUERY_POOL);
    rb_u64(s, (uint64_t)queryPool);
    rb_u32(s, firstQuery);
    rb_u32(s, queryCount);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdWriteTimestamp(
        VkCommandBuffer commandBuffer, VkPipelineStageFlagBits pipelineStage, VkQueryPool queryPool, uint32_t query) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_WRITE_TIMESTAMP);
    rb_u32(s, (uint32_t)pipelineStage);
    rb_u64(s, (uint64_t)queryPool);
    rb_u32(s, query);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdWriteTimestamp2(
        VkCommandBuffer commandBuffer, VkPipelineStageFlags2 stage, VkQueryPool queryPool, uint32_t query) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_WRITE_TIMESTAMP2);
    rb_u64(s, stage);
    rb_u64(s, (uint64_t)queryPool);
    rb_u32(s, query);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdCopyQueryPoolResults(
        VkCommandBuffer commandBuffer, VkQueryPool queryPool, uint32_t firstQuery, uint32_t queryCount,
        VkBuffer dstBuffer, VkDeviceSize dstOffset, VkDeviceSize stride, VkQueryResultFlags flags) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_COPY_QUERY_POOL_RESULTS);
    rb_u64(s, (uint64_t)queryPool);
    rb_u32(s, firstQuery);
    rb_u32(s, queryCount);
    rb_u64(s, (uint64_t)dstBuffer);
    rb_u64(s, dstOffset);
    rb_u64(s, stride);
    rb_u32(s, flags);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdExecuteCommands(
        VkCommandBuffer commandBuffer, uint32_t commandBufferCount, const VkCommandBuffer *pCommandBuffers) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_EXECUTE_COMMANDS);
    rb_u32(s, commandBufferCount);
    for (uint32_t i = 0u; i < commandBufferCount; ++i) {
        rb_u64(s, ((IcdCmdBuf *)pCommandBuffers[i])->remote_id);
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBindTransformFeedbackBuffersEXT(
        VkCommandBuffer commandBuffer, uint32_t firstBinding, uint32_t bindingCount,
        const VkBuffer *pBuffers, const VkDeviceSize *pOffsets, const VkDeviceSize *pSizes) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BIND_XFB_BUFFERS);
    rb_u32(s, firstBinding);
    rb_u32(s, bindingCount);
    rb_u32(s, pSizes ? 1u : 0u);
    for (uint32_t i = 0u; i < bindingCount; ++i) {
        rb_u64(s, (uint64_t)pBuffers[i]);
        rb_u64(s, pOffsets[i]);
        if (pSizes) rb_u64(s, pSizes[i]);
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBeginTransformFeedbackEXT(
        VkCommandBuffer commandBuffer, uint32_t firstCounterBuffer, uint32_t counterBufferCount,
        const VkBuffer *pCounterBuffers, const VkDeviceSize *pCounterBufferOffsets) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BEGIN_XFB);
    rb_u32(s, firstCounterBuffer);
    rb_u32(s, counterBufferCount);
    rb_u32(s, pCounterBuffers ? 1u : 0u);
    rb_u32(s, pCounterBufferOffsets ? 1u : 0u);
    for (uint32_t i = 0u; i < counterBufferCount; ++i) {
        if (pCounterBuffers) rb_u64(s, (uint64_t)pCounterBuffers[i]);
        if (pCounterBufferOffsets) rb_u64(s, pCounterBufferOffsets[i]);
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdEndTransformFeedbackEXT(
        VkCommandBuffer commandBuffer, uint32_t firstCounterBuffer, uint32_t counterBufferCount,
        const VkBuffer *pCounterBuffers, const VkDeviceSize *pCounterBufferOffsets) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_END_XFB);
    rb_u32(s, firstCounterBuffer);
    rb_u32(s, counterBufferCount);
    rb_u32(s, pCounterBuffers ? 1u : 0u);
    rb_u32(s, pCounterBufferOffsets ? 1u : 0u);
    for (uint32_t i = 0u; i < counterBufferCount; ++i) {
        if (pCounterBuffers) rb_u64(s, (uint64_t)pCounterBuffers[i]);
        if (pCounterBufferOffsets) rb_u64(s, pCounterBufferOffsets[i]);
    }
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdBeginQueryIndexedEXT(
        VkCommandBuffer commandBuffer, VkQueryPool queryPool, uint32_t query,
        VkQueryControlFlags flags, uint32_t index) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_BEGIN_QUERY_INDEXED);
    rb_u64(s, (uint64_t)queryPool);
    rb_u32(s, query);
    rb_u32(s, flags);
    rb_u32(s, index);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdEndQueryIndexedEXT(
        VkCommandBuffer commandBuffer, VkQueryPool queryPool, uint32_t query, uint32_t index) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_END_QUERY_INDEXED);
    rb_u64(s, (uint64_t)queryPool);
    rb_u32(s, query);
    rb_u32(s, index);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdDrawIndirectByteCountEXT(
        VkCommandBuffer commandBuffer, uint32_t instanceCount, uint32_t firstInstance,
        VkBuffer counterBuffer, VkDeviceSize counterBufferOffset, uint32_t counterOffset, uint32_t vertexStride) {
    RemBuf *s = &((IcdCmdBuf *)commandBuffer)->stream;
    rb_u32(s, CMD_DRAW_INDIRECT_BYTE_COUNT);
    rb_u32(s, instanceCount);
    rb_u32(s, firstInstance);
    rb_u64(s, (uint64_t)counterBuffer);
    rb_u64(s, counterBufferOffset);
    rb_u32(s, counterOffset);
    rb_u32(s, vertexStride);
}
