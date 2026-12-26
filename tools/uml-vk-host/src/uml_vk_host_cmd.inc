/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Included by uml_vk_host.c — replays a batched command buffer stream on the Host VkDevice.
 * Every handle lookup is strictly type-checked via UmlVkHandleTable and every array/fn pointer
 * is bounds-checked and NULL-checked. */

static inline bool cmd_lookup_buf(const HostSession *s, uint64_t dev_id, uint64_t id, VkBuffer *out) {
    if (id == 0u) { *out = VK_NULL_HANDLE; return true; }
    uint64_t raw = 0u;
    if (!uml_vk_ht_lookup_owned(&s->ht, id, UML_VK_HT_BUFFER, dev_id, &raw, NULL)) return false;
    *out = (VkBuffer)raw;
    return true;
}

static inline bool cmd_lookup_img(const HostSession *s, uint64_t dev_id, uint64_t id, VkImage *out) {
    if (id == 0u) { *out = VK_NULL_HANDLE; return true; }
    uint64_t raw = 0u;
    if (!uml_vk_ht_lookup_owned(&s->ht, id, UML_VK_HT_IMAGE, dev_id, &raw, NULL)) return false;
    *out = (VkImage)raw;
    return true;
}

static inline bool cmd_lookup_img_view(const HostSession *s, uint64_t dev_id, uint64_t id, VkImageView *out) {
    if (id == 0u) { *out = VK_NULL_HANDLE; return true; }
    uint64_t raw = 0u;
    if (!uml_vk_ht_lookup_owned(&s->ht, id, UML_VK_HT_IMAGE_VIEW, dev_id, &raw, NULL)) return false;
    *out = (VkImageView)raw;
    return true;
}

static inline bool cmd_lookup_buf_view(const HostSession *s, uint64_t dev_id, uint64_t id, VkBufferView *out) {
    if (id == 0u) { *out = VK_NULL_HANDLE; return true; }
    uint64_t raw = 0u;
    if (!uml_vk_ht_lookup_owned(&s->ht, id, UML_VK_HT_BUFFER_VIEW, dev_id, &raw, NULL)) return false;
    *out = (VkBufferView)raw;
    return true;
}

static inline bool cmd_lookup_sampler(const HostSession *s, uint64_t dev_id, uint64_t id, VkSampler *out) {
    if (id == 0u) { *out = VK_NULL_HANDLE; return true; }
    uint64_t raw = 0u;
    if (!uml_vk_ht_lookup_owned(&s->ht, id, UML_VK_HT_SAMPLER, dev_id, &raw, NULL)) return false;
    *out = (VkSampler)raw;
    return true;
}

static inline bool cmd_lookup_handle(const HostSession *s, uint64_t dev_id, uint64_t id,
                                     UmlVkHandleType expected, uint64_t *raw_out) {
    if (id == 0u) { *raw_out = 0u; return true; }
    return uml_vk_ht_lookup_owned(&s->ht, id, expected, dev_id, raw_out, NULL);
}

static VkPipelineStageFlags host_stage2_to_stage1(VkPipelineStageFlags2 s2) {
    VkPipelineStageFlags out = 0u;
    if (s2 & VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT) out |= VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT) out |= VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT;
    if (s2 & (VK_PIPELINE_STAGE_2_VERTEX_INPUT_BIT |
              VK_PIPELINE_STAGE_2_INDEX_INPUT_BIT |
              VK_PIPELINE_STAGE_2_VERTEX_ATTRIBUTE_INPUT_BIT)) out |= VK_PIPELINE_STAGE_VERTEX_INPUT_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT) out |= VK_PIPELINE_STAGE_VERTEX_SHADER_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_TESSELLATION_CONTROL_SHADER_BIT) out |= VK_PIPELINE_STAGE_TESSELLATION_CONTROL_SHADER_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_TESSELLATION_EVALUATION_SHADER_BIT) out |= VK_PIPELINE_STAGE_TESSELLATION_EVALUATION_SHADER_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_GEOMETRY_SHADER_BIT) out |= VK_PIPELINE_STAGE_GEOMETRY_SHADER_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT) out |= VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT) out |= VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT) out |= VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT) out |= VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT) out |= VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
    if (s2 & (VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT |
              VK_PIPELINE_STAGE_2_COPY_BIT |
              VK_PIPELINE_STAGE_2_RESOLVE_BIT |
              VK_PIPELINE_STAGE_2_BLIT_BIT |
              VK_PIPELINE_STAGE_2_CLEAR_BIT)) out |= VK_PIPELINE_STAGE_TRANSFER_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_BOTTOM_OF_PIPE_BIT) out |= VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_HOST_BIT) out |= VK_PIPELINE_STAGE_HOST_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT) out |= VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT;
    if (s2 & VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT) out |= VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
    if (s2 & (VK_PIPELINE_STAGE_2_PRE_RASTERIZATION_SHADERS_BIT)) {
        out |= VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_GEOMETRY_SHADER_BIT;
    }
    if (out == 0u && s2 != 0u) out = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
    return out;
}

static VkAccessFlags host_access2_to_access1(VkAccessFlags2 a2) {
    VkAccessFlags out = 0u;
    if (a2 & VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT) out |= VK_ACCESS_INDIRECT_COMMAND_READ_BIT;
    if (a2 & VK_ACCESS_2_INDEX_READ_BIT) out |= VK_ACCESS_INDEX_READ_BIT;
    if (a2 & VK_ACCESS_2_VERTEX_ATTRIBUTE_READ_BIT) out |= VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT;
    if (a2 & VK_ACCESS_2_UNIFORM_READ_BIT) out |= VK_ACCESS_UNIFORM_READ_BIT;
    if (a2 & VK_ACCESS_2_INPUT_ATTACHMENT_READ_BIT) out |= VK_ACCESS_INPUT_ATTACHMENT_READ_BIT;
    if (a2 & (VK_ACCESS_2_SHADER_READ_BIT |
              VK_ACCESS_2_SHADER_SAMPLED_READ_BIT |
              VK_ACCESS_2_SHADER_STORAGE_READ_BIT)) out |= VK_ACCESS_SHADER_READ_BIT;
    if (a2 & (VK_ACCESS_2_SHADER_WRITE_BIT |
              VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT)) out |= VK_ACCESS_SHADER_WRITE_BIT;
    if (a2 & VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT) out |= VK_ACCESS_COLOR_ATTACHMENT_READ_BIT;
    if (a2 & VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT) out |= VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
    if (a2 & VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT) out |= VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT;
    if (a2 & VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT) out |= VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
    if (a2 & VK_ACCESS_2_TRANSFER_READ_BIT) out |= VK_ACCESS_TRANSFER_READ_BIT;
    if (a2 & VK_ACCESS_2_TRANSFER_WRITE_BIT) out |= VK_ACCESS_TRANSFER_WRITE_BIT;
    if (a2 & VK_ACCESS_2_HOST_READ_BIT) out |= VK_ACCESS_HOST_READ_BIT;
    if (a2 & VK_ACCESS_2_HOST_WRITE_BIT) out |= VK_ACCESS_HOST_WRITE_BIT;
    if (a2 & VK_ACCESS_2_MEMORY_READ_BIT) out |= VK_ACCESS_MEMORY_READ_BIT;
    if (a2 & VK_ACCESS_2_MEMORY_WRITE_BIT) out |= VK_ACCESS_MEMORY_WRITE_BIT;
    return out;
}

static void host_cmd_stats_add(HostCmdStats *st, uint32_t op) {
    if (!st) return;
    st->ops++;
    st->last_op = op;
    switch (op) {
    case CMD_BEGIN_RENDER_PASS:
    case CMD_BEGIN_RENDER_PASS2:
        st->rps++;
        break;
    case CMD_BEGIN_RENDERING:
        st->dyn_rend++;
        break;
    case CMD_PUSH_DESC_SET:
        st->push_desc++;
        break;
    case CMD_DRAW:
    case CMD_DRAW_INDEXED:
    case CMD_DRAW_INDIRECT:
    case CMD_DRAW_INDEXED_INDIRECT:
    case CMD_DRAW_INDIRECT_COUNT:
    case CMD_DRAW_INDEXED_INDIRECT_COUNT:
    case CMD_DRAW_INDIRECT_BYTE_COUNT:
        st->draws++;
        break;
    case CMD_DISPATCH:
    case CMD_DISPATCH_BASE:
    case CMD_DISPATCH_INDIRECT:
        st->dispatches++;
        break;
    case CMD_COPY_BUFFER:
    case CMD_COPY_BUFFER2:
    case CMD_COPY_IMAGE:
    case CMD_COPY_IMAGE2:
    case CMD_COPY_BUFFER_TO_IMAGE:
    case CMD_COPY_BUFFER_TO_IMAGE2:
    case CMD_COPY_IMAGE_TO_BUFFER:
    case CMD_COPY_IMAGE_TO_BUFFER2:
    case CMD_RESOLVE_IMAGE:
    case CMD_RESOLVE_IMAGE2:
    case CMD_FILL_BUFFER:
    case CMD_UPDATE_BUFFER:
        st->copies++;
        break;
    case CMD_BLIT_IMAGE:
    case CMD_BLIT_IMAGE2:
        st->blits++;
        break;
    case CMD_CLEAR_COLOR_IMAGE:
    case CMD_CLEAR_DEPTH_STENCIL_IMAGE:
    case CMD_CLEAR_ATTACHMENTS:
        st->clears++;
        break;
    case CMD_PIPELINE_BARRIER:
    case CMD_PIPELINE_BARRIER2:
        st->barriers++;
        break;
    case CMD_SET_EVENT:
    case CMD_SET_EVENT2:
    case CMD_RESET_EVENT:
    case CMD_RESET_EVENT2:
    case CMD_WAIT_EVENTS:
    case CMD_WAIT_EVENTS2:
        st->events++;
        break;
    case CMD_BEGIN_QUERY:
    case CMD_END_QUERY:
    case CMD_RESET_QUERY_POOL:
    case CMD_WRITE_TIMESTAMP:
    case CMD_WRITE_TIMESTAMP2:
    case CMD_COPY_QUERY_POOL_RESULTS:
    case CMD_BEGIN_QUERY_INDEXED:
    case CMD_END_QUERY_INDEXED:
        st->queries++;
        break;
    case CMD_EXECUTE_COMMANDS:
        st->exec_sec++;
        break;
    default:
        break;
    }
}

static void host_cmd_emit_full_barrier(const HostDevFns *df, VkCommandBuffer cmd) {
    if (!df || !df->vkCmdPipelineBarrier) return;
    VkMemoryBarrier mb = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT,
        .dstAccessMask = VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT,
    };
    df->vkCmdPipelineBarrier(cmd,
                             VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                             VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                             0u, 1u, &mb, 0u, NULL, 0u, NULL);
}

static void host_cmd_record_rp_fb(HostDevice *hd, HostCmdStats *out_stats,
                                  uint8_t rp_kind, uint64_t rp_id, uint64_t fb_id,
                                  uint32_t view_count, const uint64_t *view_ids) {
    if (!out_stats || !hd || !hd->trace_sync || out_stats->detail.rp_att_count != 0u) return;
    HostRpMeta rpm;
    HostFbMeta fbm;
    out_stats->detail.rp_kind = rp_kind;
    out_stats->detail.rp_id = rp_id;
    out_stats->detail.fb_id = fb_id;
    if (host_meta_lookup_rp(hd, rp_id, &rpm)) {
        out_stats->detail.rp_att_count = rpm.att_count;
        out_stats->detail.rp_fmt = rpm.fmt0;
        out_stats->detail.rp_load_op = rpm.load_op0;
        out_stats->detail.rp_store_op = rpm.store_op0;
        out_stats->detail.rp_init_lay = rpm.init_lay0;
        out_stats->detail.rp_final_lay = rpm.final_lay0;
    }
    if (host_meta_lookup_fb(hd, fb_id, &fbm)) {
        out_stats->detail.fb_width = fbm.width;
        out_stats->detail.fb_height = fbm.height;
        out_stats->detail.fb_att_count = fbm.att_count;
        memcpy(out_stats->detail.att_img_id, fbm.att_img_id, sizeof(out_stats->detail.att_img_id));
        memcpy(out_stats->detail.att_img_gen, fbm.att_img_gen, sizeof(out_stats->detail.att_img_gen));
    }
    /* For imageless framebuffers the attachment belongs to this begin,
     * not to the cached framebuffer. Keep only protocol IDs and generations. */
    if (view_count) {
        HostCmdDetail *d = &out_stats->detail;
        d->fb_att_count = view_count < 4u ? view_count : 4u;
        for (uint32_t i = 0; i < d->fb_att_count; ++i) {
            HostViewMeta vm = {0};
            host_meta_lookup_view(hd, view_ids[i], &vm);
            d->att_img_id[i] = vm.img_id;
            d->att_img_gen[i] = vm.img_gen;
        }
    }
}

/* Isolated Winit control. Materialize the opaque instanced background before
 * source-over, keeping the same image, layout, draw order and command buffer.
 * The begin packet's pointers are block-local, so own the one attachment. */
typedef struct HostColorResume {
    VkRenderingInfo dynamic;
    VkRenderingAttachmentInfo color;
    VkRenderPassBeginInfo pass;
    VkRenderPassAttachmentBeginInfo attachments;
    VkImageView view;
} HostColorResume;

static void host_save_color_pass(HostColorResume *saved, HostDevice *hd, uint64_t id,
                                 const VkRenderPassBeginInfo *bi, uint32_t contents) {
    HostRpMeta rp;
    if (contents != VK_SUBPASS_CONTENTS_INLINE || !hd->fn.vkCmdEndRenderPass ||
        !hd->fn.vkCmdBeginRenderPass || !host_meta_lookup_rp(hd, id, &rp) || !rp.restartable) return;
    if (bi->pNext) {
        const VkRenderPassAttachmentBeginInfo *views = bi->pNext;
        if (views->attachmentCount != 1u || !views->pAttachments[0]) return;
        saved->view = views->pAttachments[0];
        saved->attachments = *views;
        saved->attachments.pAttachments = &saved->view;
    }
    saved->pass = *bi;
    saved->pass.pNext = bi->pNext ? &saved->attachments : NULL;
    saved->pass.clearValueCount = 0;
    saved->pass.pClearValues = NULL;
}

static void host_save_color_rendering(HostColorResume *saved, const VkRenderingInfo *ri) {
    const VkRenderingAttachmentInfo *a = ri->pColorAttachments;
    if (ri->flags || ri->viewMask || ri->layerCount != 1 || ri->colorAttachmentCount != 1 ||
        ri->pDepthAttachment || ri->pStencilAttachment || !a->imageView || a->resolveMode ||
        a->imageLayout != VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL ||
        a->loadOp != VK_ATTACHMENT_LOAD_OP_LOAD || a->storeOp != VK_ATTACHMENT_STORE_OP_STORE) return;
    saved->color = *a;
    saved->dynamic = *ri;
    saved->dynamic.pColorAttachments = &saved->color;
}

static void host_color_boundary(const HostDevFns *df, VkCommandBuffer cmd, HostColorMode mode,
                                const HostColorResume *saved, HostCmdStats *stats) {
    HostCmdDetail *d = &stats->detail;
    if (stats->draws < 2 || stats->rps + stats->dyn_rend != 1 || stats->queries ||
        stats->exec_sec || stats->clears || d->draw_detail_count != stats->draws || d->draw_indexed_mask ||
        d->draw_depth_mask || (d->draw_blend_mask & 3u) != 2 || (d->draw_over_mask & 3u) != 2 ||
        !d->draw_pipe_id[0] || d->draw_cnt[0] != 4 || d->draw_inst[0] <= 1 ||
        d->draw_cnt[1] != 4 || d->draw_inst[1] != 1 ||
        (d->rp_fmt != VK_FORMAT_B8G8R8A8_UNORM && d->rp_fmt != VK_FORMAT_R8G8B8A8_UNORM)) return;
    /* Second control: also store each draw in the contiguous source-over
     * run, including its last draw before the next opaque primitive. */
    uint32_t i = stats->draws - 1u;
    if (i > 1 && (mode != COLOR_EACH_OVER || d->color_restarts != i - 1u ||
        !(d->draw_over_mask & (1u << (i - 1u))) || d->draw_pipe_id[i - 1] != d->draw_pipe_id[1] ||
        d->draw_inst[i - 1] != 1 || d->draw_cnt[i - 1] != 4)) return;
    if (saved->dynamic.sType) df->vkCmdEndRenderingKHR(cmd);
    else if (saved->pass.sType) df->vkCmdEndRenderPass(cmd);
    else return;
    /* STORE -> LOAD and blending on the same color attachment. No layout
     * change, queue idle, or dependency inside a rendering instance. */
    const VkMemoryBarrier barrier = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
    };
    df->vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                             VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                             0, 1, &barrier, 0, NULL, 0, NULL);
    if (saved->dynamic.sType) df->vkCmdBeginRenderingKHR(cmd, &saved->dynamic);
    else df->vkCmdBeginRenderPass(cmd, &saved->pass, VK_SUBPASS_CONTENTS_INLINE);
    ++d->color_restarts;
}

static VkResult host_replay_cmd_stream(HostSession *s, HostDevice *hd, VkCommandBuffer cmd,
                                       const uint8_t *stream, size_t stream_len,
                                       uint32_t *out_fail_op, size_t *out_fail_offset,
                                       HostCmdStats *out_stats) {
    RemReader r;
    rr_init(&r, stream, stream_len);
    HostDevFns *df = &hd->fn;
    uint32_t draws_seen = 0u;
    uint32_t bound_desc_ver = 0u;
    uint64_t last_bind = 0u;
    uint64_t set_zero = 0u;
    HostColorResume resume = {0};
    const HostColorMode boundary = out_stats && hd->trace_sync && df->vkCmdPipelineBarrier &&
        !hd->diag_force_load_clear && !hd->diag_max_draws && !hd->diag_skip_fs_hash ?
        host_color_mode() : COLOR_KEEP;
    HostPipeMeta bound_pipe;
    memset(&bound_pipe, 0, sizeof(bound_pipe));
    if (out_fail_op) *out_fail_op = 0u;
    if (out_fail_offset) *out_fail_offset = 0u;

    while (r.pos < r.len && !r.err) {
        size_t op_off = r.pos;
        uint32_t op = rr_u32(&r);
        if (out_fail_op) *out_fail_op = op;
        if (out_fail_offset) *out_fail_offset = op_off;
        if (r.err) break;
        if (out_stats) host_cmd_stats_add(out_stats, op);
        switch (op) {
        case CMD_BEGIN_RENDER_PASS: {
            uint64_t rp_id = rr_u64(&r);
            uint64_t fb_id = rr_u64(&r);
            VkRect2D area;
            memset(&area, 0, sizeof(area));
            rr_read(&r, &area, sizeof(area));
            uint32_t cv_cnt = rr_u32(&r);
            uint32_t contents = rr_u32(&r);
            uint32_t has_imageless = rr_u32(&r);
            uint64_t rp_raw = 0u, fb_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rp_id, UML_VK_HT_RENDER_PASS, &rp_raw) ||
                !cmd_lookup_handle(s, hd->id, fb_id, UML_VK_HT_FRAMEBUFFER, &fb_raw)) {
                return VK_ERROR_UNKNOWN;
            }
            if (cv_cnt > VKREM_MAX_ATTACHMENTS * 2u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkClearValue cvs[VKREM_MAX_ATTACHMENTS * 2u];
            memset(cvs, 0, sizeof(cvs));
            if (cv_cnt > 0u) {
                rr_read(&r, cvs, (size_t)cv_cnt * sizeof(VkClearValue));
            }
            if (hd->diag_force_load_clear) {
                /* The trace ring can evict live passes. Keep the mask on the owned handle. */
                void *mask = NULL;
                if (!uml_vk_ht_lookup_owned(&s->ht, rp_id, UML_VK_HT_RENDER_PASS, hd->id,
                                            NULL, &mask)) return VK_ERROR_UNKNOWN;
                uint32_t bits = (uint32_t)(uintptr_t)mask;
                for (uint32_t i = 0u; bits; ++i, bits >>= 1u) {
                    if (!(bits & 1u)) continue;
                    if (i >= VKREM_MAX_ATTACHMENTS * 2u) return VK_ERROR_UNKNOWN;
                    memset(&cvs[i], 0, sizeof(cvs[i]));
                    if (cv_cnt <= i) cv_cnt = i + 1u;
                }
            }
            VkRenderPassAttachmentBeginInfo att_bi = {
                .sType = VK_STRUCTURE_TYPE_RENDER_PASS_ATTACHMENT_BEGIN_INFO,
            };
            VkImageView att_views[VKREM_MAX_ATTACHMENTS * 2u];
            uint64_t view_ids[4] = {0};
            if (has_imageless) {
                uint32_t vc = rr_u32(&r);
                if (vc > VKREM_MAX_ATTACHMENTS * 2u) return VK_ERROR_OUT_OF_HOST_MEMORY;
                for (uint32_t i = 0u; i < vc; ++i) {
                    uint64_t vid = rr_u64(&r);
                    if (i < 4u) view_ids[i] = vid;
                    if (!cmd_lookup_img_view(s, hd->id, vid, &att_views[i])) return VK_ERROR_UNKNOWN;
                }
                att_bi.attachmentCount = vc;
                att_bi.pAttachments = vc ? att_views : NULL;
            }
            VkRenderPassBeginInfo rpbi = {
                .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
                .pNext = has_imageless ? &att_bi : NULL,
                .renderPass = (VkRenderPass)rp_raw,
                .framebuffer = (VkFramebuffer)fb_raw,
                .renderArea = area,
                .clearValueCount = cv_cnt,
                .pClearValues = cv_cnt ? cvs : NULL,
            };
            if (!r.err && df->vkCmdBeginRenderPass) {
                host_cmd_record_rp_fb(hd, out_stats, 1u, rp_id, fb_id, att_bi.attachmentCount, view_ids);
                if (hd->diag_force_full_barrier) host_cmd_emit_full_barrier(df, cmd);
                df->vkCmdBeginRenderPass(cmd, &rpbi, (VkSubpassContents)contents);
                if (boundary) host_save_color_pass(&resume, hd, rp_id, &rpbi, contents);
            }
            break;
        }
        case CMD_BEGIN_RENDER_PASS2: {
            uint64_t rp_id = rr_u64(&r);
            uint64_t fb_id = rr_u64(&r);
            VkRect2D area;
            memset(&area, 0, sizeof(area));
            rr_read(&r, &area, sizeof(area));
            uint32_t cv_cnt = rr_u32(&r);
            uint32_t contents = rr_u32(&r);
            uint32_t has_imageless = rr_u32(&r);
            uint64_t rp_raw = 0u, fb_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rp_id, UML_VK_HT_RENDER_PASS, &rp_raw) ||
                !cmd_lookup_handle(s, hd->id, fb_id, UML_VK_HT_FRAMEBUFFER, &fb_raw)) {
                return VK_ERROR_UNKNOWN;
            }
            if (cv_cnt > VKREM_MAX_ATTACHMENTS * 2u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkClearValue cvs[VKREM_MAX_ATTACHMENTS * 2u];
            memset(cvs, 0, sizeof(cvs));
            if (cv_cnt > 0u) {
                rr_read(&r, cvs, (size_t)cv_cnt * sizeof(VkClearValue));
            }
            if (hd->diag_force_load_clear) {
                /* The trace ring can evict live passes. Keep the mask on the owned handle. */
                void *mask = NULL;
                if (!uml_vk_ht_lookup_owned(&s->ht, rp_id, UML_VK_HT_RENDER_PASS, hd->id,
                                            NULL, &mask)) return VK_ERROR_UNKNOWN;
                uint32_t bits = (uint32_t)(uintptr_t)mask;
                for (uint32_t i = 0u; bits; ++i, bits >>= 1u) {
                    if (!(bits & 1u)) continue;
                    if (i >= VKREM_MAX_ATTACHMENTS * 2u) return VK_ERROR_UNKNOWN;
                    memset(&cvs[i], 0, sizeof(cvs[i]));
                    if (cv_cnt <= i) cv_cnt = i + 1u;
                }
            }
            VkRenderPassAttachmentBeginInfo att_bi = {
                .sType = VK_STRUCTURE_TYPE_RENDER_PASS_ATTACHMENT_BEGIN_INFO,
            };
            VkImageView att_views[VKREM_MAX_ATTACHMENTS * 2u];
            uint64_t view_ids[4] = {0};
            if (has_imageless) {
                uint32_t vc = rr_u32(&r);
                if (vc > VKREM_MAX_ATTACHMENTS * 2u) return VK_ERROR_OUT_OF_HOST_MEMORY;
                for (uint32_t i = 0u; i < vc; ++i) {
                    uint64_t vid = rr_u64(&r);
                    if (i < 4u) view_ids[i] = vid;
                    if (!cmd_lookup_img_view(s, hd->id, vid, &att_views[i])) return VK_ERROR_UNKNOWN;
                }
                att_bi.attachmentCount = vc;
                att_bi.pAttachments = vc ? att_views : NULL;
            }
            VkRenderPassBeginInfo rpbi = {
                .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
                .pNext = has_imageless ? &att_bi : NULL,
                .renderPass = (VkRenderPass)rp_raw,
                .framebuffer = (VkFramebuffer)fb_raw,
                .renderArea = area,
                .clearValueCount = cv_cnt,
                .pClearValues = cv_cnt ? cvs : NULL,
            };
            VkSubpassBeginInfo sbi = {
                .sType = VK_STRUCTURE_TYPE_SUBPASS_BEGIN_INFO,
                .contents = (VkSubpassContents)contents,
            };
            if (!r.err) {
                host_cmd_record_rp_fb(hd, out_stats, 2u, rp_id, fb_id, att_bi.attachmentCount, view_ids);
                if (hd->diag_force_full_barrier) host_cmd_emit_full_barrier(df, cmd);
                if (df->vkCmdBeginRenderPass2KHR) {
                    df->vkCmdBeginRenderPass2KHR(cmd, &rpbi, &sbi);
                } else if (df->vkCmdBeginRenderPass) {
                    df->vkCmdBeginRenderPass(cmd, &rpbi, (VkSubpassContents)contents);
                }
                if (boundary) host_save_color_pass(&resume, hd, rp_id, &rpbi, contents);
            }
            break;
        }
        case CMD_NEXT_SUBPASS: {
            uint32_t contents = rr_u32(&r);
            if (!r.err && df->vkCmdNextSubpass) df->vkCmdNextSubpass(cmd, (VkSubpassContents)contents);
            break;
        }
        case CMD_NEXT_SUBPASS2: {
            uint32_t contents = rr_u32(&r);
            if (!r.err) {
                if (df->vkCmdNextSubpass2KHR) {
                    VkSubpassBeginInfo sbi = {
                        .sType = VK_STRUCTURE_TYPE_SUBPASS_BEGIN_INFO,
                        .contents = (VkSubpassContents)contents,
                    };
                    VkSubpassEndInfo sei = { .sType = VK_STRUCTURE_TYPE_SUBPASS_END_INFO };
                    df->vkCmdNextSubpass2KHR(cmd, &sbi, &sei);
                } else if (df->vkCmdNextSubpass) {
                    df->vkCmdNextSubpass(cmd, (VkSubpassContents)contents);
                }
            }
            break;
        }
        case CMD_END_RENDER_PASS: {
            resume.pass.sType = 0;
            if (df->vkCmdEndRenderPass) df->vkCmdEndRenderPass(cmd);
            if (hd->diag_force_full_barrier) host_cmd_emit_full_barrier(df, cmd);
            break;
        }
        case CMD_END_RENDER_PASS2: {
            resume.pass.sType = 0;
            if (df->vkCmdEndRenderPass2KHR) {
                VkSubpassEndInfo sei = { .sType = VK_STRUCTURE_TYPE_SUBPASS_END_INFO };
                df->vkCmdEndRenderPass2KHR(cmd, &sei);
            } else if (df->vkCmdEndRenderPass) {
                df->vkCmdEndRenderPass(cmd);
            }
            if (hd->diag_force_full_barrier) host_cmd_emit_full_barrier(df, cmd);
            break;
        }
        case CMD_BEGIN_RENDERING: {
            VkRenderingInfo ri;
            memset(&ri, 0, sizeof(ri));
            ri.sType = VK_STRUCTURE_TYPE_RENDERING_INFO;
            ri.flags = rr_u32(&r);
            rr_read(&r, &ri.renderArea, sizeof(VkRect2D));
            ri.layerCount = rr_u32(&r);
            ri.viewMask = rr_u32(&r);
            uint32_t color_cnt = rr_u32(&r);
            uint32_t has_depth = rr_u32(&r);
            uint32_t has_stencil = rr_u32(&r);
            if (color_cnt > VKREM_MAX_ATTACHMENTS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkRenderingAttachmentInfo color_atts[VKREM_MAX_ATTACHMENTS];
            uint64_t color_view_ids[VKREM_MAX_ATTACHMENTS];
            VkRenderingAttachmentInfo depth_att;
            VkRenderingAttachmentInfo stencil_att;
            memset(color_atts, 0, sizeof(color_atts));
            memset(color_view_ids, 0, sizeof(color_view_ids));
            memset(&depth_att, 0, sizeof(depth_att));
            memset(&stencil_att, 0, sizeof(stencil_att));
            for (uint32_t i = 0u; i < color_cnt; ++i) {
                color_atts[i].sType = VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO;
                uint64_t cvid = rr_u64(&r);
                color_view_ids[i] = cvid;
                if (!cmd_lookup_img_view(s, hd->id, cvid, &color_atts[i].imageView)) return VK_ERROR_UNKNOWN;
                color_atts[i].imageLayout = (VkImageLayout)rr_u32(&r);
                color_atts[i].resolveMode = (VkResolveModeFlagBits)rr_u32(&r);
                if (!cmd_lookup_img_view(s, hd->id, rr_u64(&r), &color_atts[i].resolveImageView)) return VK_ERROR_UNKNOWN;
                color_atts[i].resolveImageLayout = (VkImageLayout)rr_u32(&r);
                color_atts[i].loadOp = (VkAttachmentLoadOp)rr_u32(&r);
                color_atts[i].storeOp = (VkAttachmentStoreOp)rr_u32(&r);
                rr_read(&r, &color_atts[i].clearValue, sizeof(VkClearValue));
                if (hd->diag_force_load_clear &&
                    color_atts[i].loadOp == VK_ATTACHMENT_LOAD_OP_DONT_CARE) {
                    color_atts[i].loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
                    memset(&color_atts[i].clearValue, 0, sizeof(VkClearValue));
                }
            }
            if (has_depth) {
                depth_att.sType = VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO;
                if (!cmd_lookup_img_view(s, hd->id, rr_u64(&r), &depth_att.imageView)) return VK_ERROR_UNKNOWN;
                depth_att.imageLayout = (VkImageLayout)rr_u32(&r);
                depth_att.resolveMode = (VkResolveModeFlagBits)rr_u32(&r);
                if (!cmd_lookup_img_view(s, hd->id, rr_u64(&r), &depth_att.resolveImageView)) return VK_ERROR_UNKNOWN;
                depth_att.resolveImageLayout = (VkImageLayout)rr_u32(&r);
                depth_att.loadOp = (VkAttachmentLoadOp)rr_u32(&r);
                depth_att.storeOp = (VkAttachmentStoreOp)rr_u32(&r);
                rr_read(&r, &depth_att.clearValue, sizeof(VkClearValue));
                ri.pDepthAttachment = &depth_att;
            }
            if (has_stencil) {
                stencil_att.sType = VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO;
                if (!cmd_lookup_img_view(s, hd->id, rr_u64(&r), &stencil_att.imageView)) return VK_ERROR_UNKNOWN;
                stencil_att.imageLayout = (VkImageLayout)rr_u32(&r);
                stencil_att.resolveMode = (VkResolveModeFlagBits)rr_u32(&r);
                if (!cmd_lookup_img_view(s, hd->id, rr_u64(&r), &stencil_att.resolveImageView)) return VK_ERROR_UNKNOWN;
                stencil_att.resolveImageLayout = (VkImageLayout)rr_u32(&r);
                stencil_att.loadOp = (VkAttachmentLoadOp)rr_u32(&r);
                stencil_att.storeOp = (VkAttachmentStoreOp)rr_u32(&r);
                rr_read(&r, &stencil_att.clearValue, sizeof(VkClearValue));
                ri.pStencilAttachment = &stencil_att;
            }
            ri.colorAttachmentCount = color_cnt;
            ri.pColorAttachments = color_cnt ? color_atts : NULL;
            if (!r.err && df->vkCmdBeginRenderingKHR) {
                if (out_stats && hd->trace_sync && out_stats->detail.rp_att_count == 0u) {
                    out_stats->detail.rp_kind = 3u;
                    out_stats->detail.rp_att_count = color_cnt + (has_depth ? 1u : 0u);
                    out_stats->detail.fb_width = ri.renderArea.extent.width;
                    out_stats->detail.fb_height = ri.renderArea.extent.height;
                    if (color_cnt > 0u) {
                        out_stats->detail.rp_load_op = (uint32_t)color_atts[0].loadOp;
                        out_stats->detail.rp_store_op = (uint32_t)color_atts[0].storeOp;
                        out_stats->detail.rp_init_lay = (uint32_t)color_atts[0].imageLayout;
                        out_stats->detail.rp_final_lay = (uint32_t)color_atts[0].imageLayout;
                        uint32_t cap = color_cnt > 4u ? 4u : color_cnt;
                        out_stats->detail.fb_att_count = cap;
                        for (uint32_t i = 0u; i < cap; ++i) {
                            HostViewMeta vm;
                            if (host_meta_lookup_view(hd, color_view_ids[i], &vm)) {
                                if (i == 0u) out_stats->detail.rp_fmt = vm.fmt;
                                out_stats->detail.att_img_id[i] = vm.img_id;
                                out_stats->detail.att_img_gen[i] = vm.img_gen;
                            }
                        }
                    }
                }
                if (hd->diag_force_full_barrier) host_cmd_emit_full_barrier(df, cmd);
                df->vkCmdBeginRenderingKHR(cmd, &ri);
                if (boundary && df->vkCmdEndRenderingKHR) host_save_color_rendering(&resume, &ri);
            }
            break;
        }
        case CMD_END_RENDERING: {
            resume.dynamic.sType = 0;
            if (df->vkCmdEndRenderingKHR) df->vkCmdEndRenderingKHR(cmd);
            if (hd->diag_force_full_barrier) host_cmd_emit_full_barrier(df, cmd);
            break;
        }
        case CMD_BIND_PIPELINE: {
            uint32_t bp = rr_u32(&r);
            uint64_t pipe_id = rr_u64(&r);
            uint64_t pipe_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, pipe_id, UML_VK_HT_PIPELINE, &pipe_raw)) return VK_ERROR_UNKNOWN;
            if ((hd->trace_sync || hd->diag_skip_fs_hash != 0u) &&
                !host_meta_lookup_pipe(hd, pipe_id, &bound_pipe)) {
                memset(&bound_pipe, 0, sizeof(bound_pipe));
            }
            if (!r.err && df->vkCmdBindPipeline) {
                df->vkCmdBindPipeline(cmd, (VkPipelineBindPoint)bp, (VkPipeline)pipe_raw);
            }
            break;
        }
        case CMD_BIND_VERTEX_BUFFERS: {
            uint32_t first = rr_u32(&r);
            uint32_t cnt = rr_u32(&r);
            if (cnt > VKREM_MAX_VERTEX_BINDINGS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBuffer bufs[VKREM_MAX_VERTEX_BINDINGS];
            VkDeviceSize offs[VKREM_MAX_VERTEX_BINDINGS];
            for (uint32_t i = 0u; i < cnt; ++i) {
                if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &bufs[i])) return VK_ERROR_UNKNOWN;
                offs[i] = rr_u64(&r);
            }
            if (!r.err && df->vkCmdBindVertexBuffers && cnt > 0u) {
                df->vkCmdBindVertexBuffers(cmd, first, cnt, bufs, offs);
            }
            break;
        }
        case CMD_BIND_VERTEX_BUFFERS2: {
            uint32_t first = rr_u32(&r);
            uint32_t cnt = rr_u32(&r);
            uint32_t has_sizes = rr_u32(&r);
            uint32_t has_strides = rr_u32(&r);
            if (cnt > VKREM_MAX_VERTEX_BINDINGS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBuffer bufs[VKREM_MAX_VERTEX_BINDINGS];
            VkDeviceSize offs[VKREM_MAX_VERTEX_BINDINGS];
            VkDeviceSize sizes[VKREM_MAX_VERTEX_BINDINGS];
            VkDeviceSize strides[VKREM_MAX_VERTEX_BINDINGS];
            for (uint32_t i = 0u; i < cnt; ++i) {
                if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &bufs[i])) return VK_ERROR_UNKNOWN;
                offs[i] = rr_u64(&r);
                sizes[i] = has_sizes ? rr_u64(&r) : 0u;
                strides[i] = has_strides ? rr_u64(&r) : 0u;
            }
            if (!r.err && cnt > 0u) {
                if (df->vkCmdBindVertexBuffers2EXT) {
                    df->vkCmdBindVertexBuffers2EXT(cmd, first, cnt, bufs, offs,
                                                   has_sizes ? sizes : NULL,
                                                   has_strides ? strides : NULL);
                } else if (df->vkCmdBindVertexBuffers) {
                    df->vkCmdBindVertexBuffers(cmd, first, cnt, bufs, offs);
                }
            }
            break;
        }
        case CMD_BIND_INDEX_BUFFER: {
            VkBuffer buf = VK_NULL_HANDLE;
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &buf)) return VK_ERROR_UNKNOWN;
            uint64_t off = rr_u64(&r);
            uint32_t itype = rr_u32(&r);
            if (!r.err && df->vkCmdBindIndexBuffer) {
                df->vkCmdBindIndexBuffer(cmd, buf, off, (VkIndexType)itype);
            }
            break;
        }
        case CMD_BIND_DESC_SETS: {
            uint32_t bp = rr_u32(&r);
            uint64_t layout_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_PIPELINE_LAYOUT, &layout_raw)) {
                return VK_ERROR_UNKNOWN;
            }
            uint32_t first = rr_u32(&r);
            uint32_t set_cnt = rr_u32(&r);
            uint32_t dyn_cnt = rr_u32(&r);
            if (set_cnt > 32u || dyn_cnt > 128u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkDescriptorSet sets[32];
            uint64_t bound_updates = 0;
            uint32_t dyns[128];
            for (uint32_t i = 0u; i < set_cnt; ++i) {
                uint64_t ds_id = rr_u64(&r);
                if (!first && !i && bp == VK_PIPELINE_BIND_POINT_GRAPHICS) set_zero = ds_id;
                uint64_t ds_raw = 0u;
                if (!cmd_lookup_handle(s, hd->id, ds_id, UML_VK_HT_DESCRIPTOR_SET, &ds_raw)) {
                    return VK_ERROR_UNKNOWN;
                }
                sets[i] = (VkDescriptorSet)ds_raw;
                if (out_stats && hd->trace_sync) {
                    HostDescMeta dm;
                    out_stats->detail.desc_bind_count++;
                    if (host_meta_lookup_desc(hd, ds_id, &dm)) {
                        bound_desc_ver = dm.update_ver;
                        bound_updates = host_fnv1a64_mix_u64(bound_updates, dm.content_hash);
                        out_stats->detail.desc_last_ver = dm.update_ver;
                        out_stats->detail.desc_ver_hash = host_fnv1a64_mix_u64(
                            out_stats->detail.desc_ver_hash,
                            dm.content_hash ^ ((uint64_t)dm.gen << 32) ^ dm.update_ver);
                    }
                }
            }
            for (uint32_t i = 0u; i < dyn_cnt; ++i) dyns[i] = rr_u32(&r);
            if (!r.err && df->vkCmdBindDescriptorSets) {
                if (out_stats && hd->trace_sync)
                    last_bind = host_fnv1a64_mix_u64(host_fnv1a64(stream + op_off, r.pos - op_off),
                                                    bound_updates);
                df->vkCmdBindDescriptorSets(cmd, (VkPipelineBindPoint)bp,
                                            (VkPipelineLayout)layout_raw,
                                            first, set_cnt, set_cnt ? sets : NULL,
                                            dyn_cnt, dyn_cnt ? dyns : NULL);
            }
            break;
        }
        case CMD_PUSH_CONSTANTS: {
            uint64_t layout_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_PIPELINE_LAYOUT, &layout_raw)) {
                return VK_ERROR_UNKNOWN;
            }
            uint32_t stages = rr_u32(&r);
            uint32_t offset = rr_u32(&r);
            uint32_t size = rr_u32(&r);
            if (size > 65536u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            const uint8_t *vals = rr_view(&r, size);
            if (!r.err && df->vkCmdPushConstants && vals) {
                df->vkCmdPushConstants(cmd, (VkPipelineLayout)layout_raw,
                                       (VkShaderStageFlags)stages, offset, size, vals);
            }
            break;
        }
        case CMD_PUSH_DESC_SET: {
            uint32_t bp = rr_u32(&r);
            uint64_t layout_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_PIPELINE_LAYOUT, &layout_raw)) {
                return VK_ERROR_UNKNOWN;
            }
            uint32_t set_idx = rr_u32(&r);
            uint32_t wcnt = rr_u32(&r);
            if (wcnt > 64u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkWriteDescriptorSet writes[64];
            VkDescriptorImageInfo img_infos[256];
            VkDescriptorBufferInfo buf_infos[256];
            VkBufferView tex_views[256];
            uint32_t img_used = 0u, buf_used = 0u, tex_used = 0u;
            memset(writes, 0, sizeof(writes));
            for (uint32_t i = 0u; i < wcnt; ++i) {
                writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
                writes[i].dstSet = VK_NULL_HANDLE;
                writes[i].dstBinding = rr_u32(&r);
                writes[i].dstArrayElement = rr_u32(&r);
                writes[i].descriptorCount = rr_u32(&r);
                writes[i].descriptorType = (VkDescriptorType)rr_u32(&r);
                uint32_t kind = rr_u32(&r);
                uint32_t dc = writes[i].descriptorCount;
                if (kind == 1u && dc <= 256u - img_used) {
                    writes[i].pImageInfo = &img_infos[img_used];
                    for (uint32_t j = 0u; j < dc; ++j) {
                        if (!cmd_lookup_sampler(s, hd->id, rr_u64(&r), &img_infos[img_used].sampler)) return VK_ERROR_UNKNOWN;
                        if (!cmd_lookup_img_view(s, hd->id, rr_u64(&r), &img_infos[img_used].imageView)) return VK_ERROR_UNKNOWN;
                        img_infos[img_used].imageLayout = (VkImageLayout)rr_u32(&r);
                        img_used++;
                    }
                } else if (kind == 2u && dc <= 256u - buf_used) {
                    writes[i].pBufferInfo = &buf_infos[buf_used];
                    for (uint32_t j = 0u; j < dc; ++j) {
                        uint64_t bid = rr_u64(&r);
                        if (!cmd_lookup_buf(s, hd->id, bid, &buf_infos[buf_used].buffer)) return VK_ERROR_UNKNOWN;
                        buf_infos[buf_used].offset = rr_u64(&r);
                        buf_infos[buf_used].range = rr_u64(&r);
                        if (!host_check_uniform(s, hd, writes[i].descriptorType, 0, writes[i].dstBinding,
                                                bid, buf_infos[buf_used].offset, buf_infos[buf_used].range))
                            return VK_ERROR_UNKNOWN;
                        buf_used++;
                    }
                } else if (kind == 3u && dc <= 256u - tex_used) {
                    writes[i].pTexelBufferView = &tex_views[tex_used];
                    for (uint32_t j = 0u; j < dc; ++j) {
                        if (!cmd_lookup_buf_view(s, hd->id, rr_u64(&r), &tex_views[tex_used])) return VK_ERROR_UNKNOWN;
                        tex_used++;
                    }
                } else {
                    return VK_ERROR_OUT_OF_HOST_MEMORY;
                }
            }
            if (!r.err && df->vkCmdPushDescriptorSetKHR) {
                if (!set_idx && bp == VK_PIPELINE_BIND_POINT_GRAPHICS) set_zero = 0;
                if (out_stats && hd->trace_sync) {
                    out_stats->detail.desc_push_count++;
                    bound_desc_ver++;
                    out_stats->detail.desc_last_ver = bound_desc_ver;
                    /* Wire fields carry typed IDs, bindings, layouts, offsets
                     * and ranges. No native pointers or buffer contents. */
                    last_bind = host_fnv1a64(stream + op_off, r.pos - op_off);
                    out_stats->detail.desc_ver_hash = host_fnv1a64_mix_u64(
                        out_stats->detail.desc_ver_hash, last_bind);
                }
                df->vkCmdPushDescriptorSetKHR(cmd, (VkPipelineBindPoint)bp,
                                              (VkPipelineLayout)layout_raw,
                                              set_idx, wcnt, wcnt ? writes : NULL);
            }
            break;
        }
        case CMD_SET_VIEWPORT: {
            uint32_t first = rr_u32(&r);
            uint32_t cnt = rr_u32(&r);
            if (cnt > VKREM_MAX_VIEWPORTS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkViewport vps[VKREM_MAX_VIEWPORTS];
            if (cnt > 0u) rr_read(&r, vps, (size_t)cnt * sizeof(VkViewport));
            if (!r.err && df->vkCmdSetViewport && cnt > 0u) df->vkCmdSetViewport(cmd, first, cnt, vps);
            break;
        }
        case CMD_SET_SCISSOR: {
            uint32_t first = rr_u32(&r);
            uint32_t cnt = rr_u32(&r);
            if (cnt > VKREM_MAX_VIEWPORTS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkRect2D scs[VKREM_MAX_VIEWPORTS];
            if (cnt > 0u) rr_read(&r, scs, (size_t)cnt * sizeof(VkRect2D));
            if (!r.err && df->vkCmdSetScissor && cnt > 0u) df->vkCmdSetScissor(cmd, first, cnt, scs);
            break;
        }
        case CMD_SET_LINE_WIDTH: {
            float w = rr_f32(&r);
            if (!r.err && df->vkCmdSetLineWidth) df->vkCmdSetLineWidth(cmd, w);
            break;
        }
        case CMD_SET_DEPTH_BIAS: {
            float c = rr_f32(&r), cl = rr_f32(&r), sl = rr_f32(&r);
            if (!r.err && df->vkCmdSetDepthBias) df->vkCmdSetDepthBias(cmd, c, cl, sl);
            break;
        }
        case CMD_SET_BLEND_CONSTANTS: {
            float bc[4];
            rr_read(&r, bc, sizeof(bc));
            if (!r.err && df->vkCmdSetBlendConstants) df->vkCmdSetBlendConstants(cmd, bc);
            break;
        }
        case CMD_SET_DEPTH_BOUNDS: {
            float mn = rr_f32(&r), mx = rr_f32(&r);
            if (!r.err && df->vkCmdSetDepthBounds) df->vkCmdSetDepthBounds(cmd, mn, mx);
            break;
        }
        case CMD_SET_STENCIL_COMPARE_MASK: {
            uint32_t fm = rr_u32(&r), m = rr_u32(&r);
            if (!r.err && df->vkCmdSetStencilCompareMask) df->vkCmdSetStencilCompareMask(cmd, fm, m);
            break;
        }
        case CMD_SET_STENCIL_WRITE_MASK: {
            uint32_t fm = rr_u32(&r), m = rr_u32(&r);
            if (!r.err && df->vkCmdSetStencilWriteMask) df->vkCmdSetStencilWriteMask(cmd, fm, m);
            break;
        }
        case CMD_SET_STENCIL_REFERENCE: {
            uint32_t fm = rr_u32(&r), ref = rr_u32(&r);
            if (!r.err && df->vkCmdSetStencilReference) df->vkCmdSetStencilReference(cmd, fm, ref);
            break;
        }
        case CMD_SET_CULL_MODE: {
            uint32_t cm = rr_u32(&r);
            if (!r.err && df->vkCmdSetCullModeEXT) df->vkCmdSetCullModeEXT(cmd, cm);
            break;
        }
        case CMD_SET_FRONT_FACE: {
            uint32_t ff = rr_u32(&r);
            if (!r.err && df->vkCmdSetFrontFaceEXT) df->vkCmdSetFrontFaceEXT(cmd, (VkFrontFace)ff);
            break;
        }
        case CMD_SET_PRIMITIVE_TOPOLOGY: {
            uint32_t pt = rr_u32(&r);
            if (!r.err && df->vkCmdSetPrimitiveTopologyEXT) df->vkCmdSetPrimitiveTopologyEXT(cmd, (VkPrimitiveTopology)pt);
            break;
        }
        case CMD_SET_VIEWPORT_WITH_COUNT: {
            uint32_t cnt = rr_u32(&r);
            if (cnt > VKREM_MAX_VIEWPORTS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkViewport vps[VKREM_MAX_VIEWPORTS];
            if (cnt > 0u) rr_read(&r, vps, (size_t)cnt * sizeof(VkViewport));
            if (!r.err && df->vkCmdSetViewportWithCountEXT && cnt > 0u) {
                df->vkCmdSetViewportWithCountEXT(cmd, cnt, vps);
            }
            break;
        }
        case CMD_SET_SCISSOR_WITH_COUNT: {
            uint32_t cnt = rr_u32(&r);
            if (cnt > VKREM_MAX_VIEWPORTS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkRect2D scs[VKREM_MAX_VIEWPORTS];
            if (cnt > 0u) rr_read(&r, scs, (size_t)cnt * sizeof(VkRect2D));
            if (!r.err && df->vkCmdSetScissorWithCountEXT && cnt > 0u) {
                df->vkCmdSetScissorWithCountEXT(cmd, cnt, scs);
            }
            break;
        }
        case CMD_SET_DEPTH_TEST_ENABLE: {
            uint32_t en = rr_u32(&r);
            if (!r.err && df->vkCmdSetDepthTestEnableEXT) df->vkCmdSetDepthTestEnableEXT(cmd, en);
            break;
        }
        case CMD_SET_DEPTH_WRITE_ENABLE: {
            uint32_t en = rr_u32(&r);
            if (!r.err && df->vkCmdSetDepthWriteEnableEXT) df->vkCmdSetDepthWriteEnableEXT(cmd, en);
            break;
        }
        case CMD_SET_DEPTH_COMPARE_OP: {
            uint32_t opv = rr_u32(&r);
            if (!r.err && df->vkCmdSetDepthCompareOpEXT) df->vkCmdSetDepthCompareOpEXT(cmd, (VkCompareOp)opv);
            break;
        }
        case CMD_SET_DEPTH_BOUNDS_TEST_ENABLE: {
            uint32_t en = rr_u32(&r);
            if (!r.err && df->vkCmdSetDepthBoundsTestEnableEXT) df->vkCmdSetDepthBoundsTestEnableEXT(cmd, en);
            break;
        }
        case CMD_SET_STENCIL_TEST_ENABLE: {
            uint32_t en = rr_u32(&r);
            if (!r.err && df->vkCmdSetStencilTestEnableEXT) df->vkCmdSetStencilTestEnableEXT(cmd, en);
            break;
        }
        case CMD_SET_STENCIL_OP: {
            uint32_t fm = rr_u32(&r), fo = rr_u32(&r), po = rr_u32(&r), df_op = rr_u32(&r), co = rr_u32(&r);
            if (!r.err && df->vkCmdSetStencilOpEXT) {
                df->vkCmdSetStencilOpEXT(cmd, fm, (VkStencilOp)fo, (VkStencilOp)po,
                                         (VkStencilOp)df_op, (VkCompareOp)co);
            }
            break;
        }
        case CMD_SET_LINE_STIPPLE: {
            uint32_t fac = rr_u32(&r), pat = rr_u32(&r);
            if (!r.err && df->vkCmdSetLineStippleEXT) df->vkCmdSetLineStippleEXT(cmd, fac, (uint16_t)pat);
            break;
        }
        case CMD_SET_SAMPLE_LOCATIONS: {
            VkSampleLocationsInfoEXT info = { .sType = VK_STRUCTURE_TYPE_SAMPLE_LOCATIONS_INFO_EXT };
            info.sampleLocationsPerPixel = (VkSampleCountFlagBits)rr_u32(&r);
            rr_read(&r, &info.sampleLocationGridSize, sizeof(VkExtent2D));
            info.sampleLocationsCount = rr_u32(&r);
            if (info.sampleLocationsCount > 64u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkSampleLocationEXT locs[64];
            if (info.sampleLocationsCount > 0u) {
                rr_read(&r, locs, (size_t)info.sampleLocationsCount * sizeof(VkSampleLocationEXT));
            }
            info.pSampleLocations = info.sampleLocationsCount ? locs : NULL;
            if (!r.err && df->vkCmdSetSampleLocationsEXT) df->vkCmdSetSampleLocationsEXT(cmd, &info);
            break;
        }
        case CMD_DRAW: {
            uint32_t vc = rr_u32(&r), ic = rr_u32(&r), fv = rr_u32(&r), fi = rr_u32(&r);
            if (out_stats && hd->trace_sync && out_stats->detail.draw_detail_count < 16u) {
                uint32_t di = out_stats->detail.draw_detail_count++;
                out_stats->detail.draw_cnt[di] = vc;
                out_stats->detail.draw_inst[di] = ic;
                out_stats->detail.draw_vs_hash[di] = bound_pipe.vs_hash;
                out_stats->detail.draw_fs_hash[di] = bound_pipe.fs_hash;
                out_stats->detail.draw_pipe_id[di] = bound_pipe.id;
                out_stats->detail.draw_pipe_gen[di] = bound_pipe.gen;
                out_stats->detail.draw_desc_ver[di] = bound_desc_ver;
                out_stats->detail.draw_bind_hash[di] = last_bind;
                out_stats->detail.draw_set_zero[di] = set_zero;
                if (bound_pipe.blend_enable) out_stats->detail.draw_blend_mask |= (1u << di);
                if (bound_pipe.source_over) out_stats->detail.draw_over_mask |= (1u << di);
                if (bound_pipe.depth_test) out_stats->detail.draw_depth_mask |= (1u << di);
            }
            bool skip_fs = (hd->diag_skip_fs_hash != 0u && bound_pipe.fs_hash == hd->diag_skip_fs_hash);
            bool skip_draw = skip_fs || (hd->diag_max_draws > 0u && draws_seen >= hd->diag_max_draws);
            draws_seen++;
            if (skip_draw) {
                if (out_stats) out_stats->detail.draws_skipped++;
            } else if (!r.err && df->vkCmdDraw) {
                if (boundary) host_color_boundary(df, cmd, boundary, &resume, out_stats);
                df->vkCmdDraw(cmd, vc, ic, fv, fi);
            }
            break;
        }
        case CMD_DRAW_INDEXED: {
            uint32_t ic = rr_u32(&r), inst = rr_u32(&r), fi = rr_u32(&r);
            int32_t vo = rr_i32(&r);
            uint32_t finst = rr_u32(&r);
            if (out_stats && hd->trace_sync && out_stats->detail.draw_detail_count < 16u) {
                uint32_t di = out_stats->detail.draw_detail_count++;
                out_stats->detail.draw_cnt[di] = ic;
                out_stats->detail.draw_inst[di] = inst;
                out_stats->detail.draw_vs_hash[di] = bound_pipe.vs_hash;
                out_stats->detail.draw_fs_hash[di] = bound_pipe.fs_hash;
                out_stats->detail.draw_pipe_id[di] = bound_pipe.id;
                out_stats->detail.draw_pipe_gen[di] = bound_pipe.gen;
                out_stats->detail.draw_desc_ver[di] = bound_desc_ver;
                out_stats->detail.draw_bind_hash[di] = last_bind;
                out_stats->detail.draw_set_zero[di] = set_zero;
                out_stats->detail.draw_indexed_mask |= (1u << di);
                if (bound_pipe.blend_enable) out_stats->detail.draw_blend_mask |= (1u << di);
                if (bound_pipe.source_over) out_stats->detail.draw_over_mask |= (1u << di);
                if (bound_pipe.depth_test) out_stats->detail.draw_depth_mask |= (1u << di);
            }
            bool skip_fs = (hd->diag_skip_fs_hash != 0u && bound_pipe.fs_hash == hd->diag_skip_fs_hash);
            bool skip_draw = skip_fs || (hd->diag_max_draws > 0u && draws_seen >= hd->diag_max_draws);
            draws_seen++;
            if (skip_draw) {
                if (out_stats) out_stats->detail.draws_skipped++;
            } else if (!r.err && df->vkCmdDrawIndexed) {
                df->vkCmdDrawIndexed(cmd, ic, inst, fi, vo, finst);
            }
            break;
        }
        case CMD_DRAW_INDIRECT: {
            VkBuffer buf = VK_NULL_HANDLE;
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &buf)) return VK_ERROR_UNKNOWN;
            uint64_t off = rr_u64(&r);
            uint32_t dc = rr_u32(&r), st = rr_u32(&r);
            if (!r.err && df->vkCmdDrawIndirect) df->vkCmdDrawIndirect(cmd, buf, off, dc, st);
            break;
        }
        case CMD_DRAW_INDEXED_INDIRECT: {
            VkBuffer buf = VK_NULL_HANDLE;
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &buf)) return VK_ERROR_UNKNOWN;
            uint64_t off = rr_u64(&r);
            uint32_t dc = rr_u32(&r), st = rr_u32(&r);
            if (!r.err && df->vkCmdDrawIndexedIndirect) df->vkCmdDrawIndexedIndirect(cmd, buf, off, dc, st);
            break;
        }
        case CMD_DRAW_INDIRECT_COUNT: {
            VkBuffer buf = VK_NULL_HANDLE, cbuf = VK_NULL_HANDLE;
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &buf)) return VK_ERROR_UNKNOWN;
            uint64_t off = rr_u64(&r);
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &cbuf)) return VK_ERROR_UNKNOWN;
            uint64_t coff = rr_u64(&r);
            uint32_t mdc = rr_u32(&r), st = rr_u32(&r);
            if (!r.err && df->vkCmdDrawIndirectCountKHR) {
                df->vkCmdDrawIndirectCountKHR(cmd, buf, off, cbuf, coff, mdc, st);
            }
            break;
        }
        case CMD_DRAW_INDEXED_INDIRECT_COUNT: {
            VkBuffer buf = VK_NULL_HANDLE, cbuf = VK_NULL_HANDLE;
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &buf)) return VK_ERROR_UNKNOWN;
            uint64_t off = rr_u64(&r);
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &cbuf)) return VK_ERROR_UNKNOWN;
            uint64_t coff = rr_u64(&r);
            uint32_t mdc = rr_u32(&r), st = rr_u32(&r);
            if (!r.err && df->vkCmdDrawIndexedIndirectCountKHR) {
                df->vkCmdDrawIndexedIndirectCountKHR(cmd, buf, off, cbuf, coff, mdc, st);
            }
            break;
        }
        case CMD_DISPATCH: {
            uint32_t x = rr_u32(&r), y = rr_u32(&r), z = rr_u32(&r);
            if (!r.err && df->vkCmdDispatch) df->vkCmdDispatch(cmd, x, y, z);
            break;
        }
        case CMD_DISPATCH_BASE: {
            uint32_t bx = rr_u32(&r), by = rr_u32(&r), bz = rr_u32(&r);
            uint32_t x = rr_u32(&r), y = rr_u32(&r), z = rr_u32(&r);
            if (!r.err && df->vkCmdDispatchBase) df->vkCmdDispatchBase(cmd, bx, by, bz, x, y, z);
            break;
        }
        case CMD_DISPATCH_INDIRECT: {
            VkBuffer buf = VK_NULL_HANDLE;
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &buf)) return VK_ERROR_UNKNOWN;
            uint64_t off = rr_u64(&r);
            if (!r.err && df->vkCmdDispatchIndirect) df->vkCmdDispatchIndirect(cmd, buf, off);
            break;
        }
        case CMD_COPY_BUFFER: {
            VkBuffer sb = VK_NULL_HANDLE, db = VK_NULL_HANDLE;
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &sb) || !cmd_lookup_buf(s, hd->id, rr_u64(&r), &db)) {
                return VK_ERROR_UNKNOWN;
            }
            uint32_t rc = rr_u32(&r);
            if (rc > VKREM_MAX_COPY_REGIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBufferCopy *regs = rc ? (VkBufferCopy *)malloc((size_t)rc * sizeof(VkBufferCopy)) : NULL;
            if (rc && !regs) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (rc) rr_read(&r, regs, (size_t)rc * sizeof(VkBufferCopy));
            if (!r.err && df->vkCmdCopyBuffer && rc > 0u) df->vkCmdCopyBuffer(cmd, sb, db, rc, regs);
            free(regs);
            break;
        }
        case CMD_COPY_BUFFER2: {
            VkBuffer sb = VK_NULL_HANDLE, db = VK_NULL_HANDLE;
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &sb) || !cmd_lookup_buf(s, hd->id, rr_u64(&r), &db)) {
                return VK_ERROR_UNKNOWN;
            }
            uint32_t rc = rr_u32(&r);
            if (rc > VKREM_MAX_COPY_REGIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBufferCopy2 *regs2 = rc ? (VkBufferCopy2 *)calloc(rc, sizeof(VkBufferCopy2)) : NULL;
            VkBufferCopy *regs1 = rc ? (VkBufferCopy *)calloc(rc, sizeof(VkBufferCopy)) : NULL;
            if (rc && (!regs2 || !regs1)) { free(regs2); free(regs1); return VK_ERROR_OUT_OF_HOST_MEMORY; }
            for (uint32_t i = 0u; i < rc; ++i) {
                regs2[i].sType = VK_STRUCTURE_TYPE_BUFFER_COPY_2;
                regs2[i].srcOffset = rr_u64(&r);
                regs2[i].dstOffset = rr_u64(&r);
                regs2[i].size = rr_u64(&r);
                regs1[i].srcOffset = regs2[i].srcOffset;
                regs1[i].dstOffset = regs2[i].dstOffset;
                regs1[i].size = regs2[i].size;
            }
            if (!r.err && rc > 0u) {
                if (df->vkCmdCopyBuffer2KHR) {
                    VkCopyBufferInfo2 info = {
                        .sType = VK_STRUCTURE_TYPE_COPY_BUFFER_INFO_2,
                        .srcBuffer = sb, .dstBuffer = db,
                        .regionCount = rc, .pRegions = regs2,
                    };
                    df->vkCmdCopyBuffer2KHR(cmd, &info);
                } else if (df->vkCmdCopyBuffer) {
                    df->vkCmdCopyBuffer(cmd, sb, db, rc, regs1);
                }
            }
            free(regs2);
            free(regs1);
            break;
        }
        case CMD_COPY_IMAGE: {
            VkImage si = VK_NULL_HANDLE, di = VK_NULL_HANDLE;
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &si)) return VK_ERROR_UNKNOWN;
            uint32_t sl = rr_u32(&r);
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &di)) return VK_ERROR_UNKNOWN;
            uint32_t dl = rr_u32(&r);
            uint32_t rc = rr_u32(&r);
            if (rc > VKREM_MAX_COPY_REGIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkImageCopy *regs = rc ? (VkImageCopy *)malloc((size_t)rc * sizeof(VkImageCopy)) : NULL;
            if (rc && !regs) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (rc) rr_read(&r, regs, (size_t)rc * sizeof(VkImageCopy));
            if (!r.err && df->vkCmdCopyImage && rc > 0u) {
                df->vkCmdCopyImage(cmd, si, (VkImageLayout)sl, di, (VkImageLayout)dl, rc, regs);
            }
            free(regs);
            break;
        }
        case CMD_COPY_IMAGE2: {
            VkImage si = VK_NULL_HANDLE, di = VK_NULL_HANDLE;
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &si)) return VK_ERROR_UNKNOWN;
            uint32_t sl = rr_u32(&r);
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &di)) return VK_ERROR_UNKNOWN;
            uint32_t dl = rr_u32(&r);
            uint32_t rc = rr_u32(&r);
            if (rc > VKREM_MAX_COPY_REGIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkImageCopy2 *regs2 = rc ? (VkImageCopy2 *)calloc(rc, sizeof(VkImageCopy2)) : NULL;
            VkImageCopy *regs1 = rc ? (VkImageCopy *)calloc(rc, sizeof(VkImageCopy)) : NULL;
            if (rc && (!regs2 || !regs1)) { free(regs2); free(regs1); return VK_ERROR_OUT_OF_HOST_MEMORY; }
            for (uint32_t i = 0u; i < rc; ++i) {
                rr_read(&r, &regs1[i], sizeof(VkImageCopy));
                regs2[i].sType = VK_STRUCTURE_TYPE_IMAGE_COPY_2;
                regs2[i].srcSubresource = regs1[i].srcSubresource;
                regs2[i].srcOffset = regs1[i].srcOffset;
                regs2[i].dstSubresource = regs1[i].dstSubresource;
                regs2[i].dstOffset = regs1[i].dstOffset;
                regs2[i].extent = regs1[i].extent;
            }
            if (!r.err && rc > 0u) {
                if (df->vkCmdCopyImage2KHR) {
                    VkCopyImageInfo2 info = {
                        .sType = VK_STRUCTURE_TYPE_COPY_IMAGE_INFO_2,
                        .srcImage = si, .srcImageLayout = (VkImageLayout)sl,
                        .dstImage = di, .dstImageLayout = (VkImageLayout)dl,
                        .regionCount = rc, .pRegions = regs2,
                    };
                    df->vkCmdCopyImage2KHR(cmd, &info);
                } else if (df->vkCmdCopyImage) {
                    df->vkCmdCopyImage(cmd, si, (VkImageLayout)sl, di, (VkImageLayout)dl, rc, regs1);
                }
            }
            free(regs2);
            free(regs1);
            break;
        }
        case CMD_BLIT_IMAGE: {
            VkImage si = VK_NULL_HANDLE, di = VK_NULL_HANDLE;
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &si)) return VK_ERROR_UNKNOWN;
            uint32_t sl = rr_u32(&r);
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &di)) return VK_ERROR_UNKNOWN;
            uint32_t dl = rr_u32(&r);
            uint32_t rc = rr_u32(&r), flt = rr_u32(&r);
            if (rc > VKREM_MAX_COPY_REGIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkImageBlit *regs = rc ? (VkImageBlit *)malloc((size_t)rc * sizeof(VkImageBlit)) : NULL;
            if (rc && !regs) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (rc) rr_read(&r, regs, (size_t)rc * sizeof(VkImageBlit));
            if (!r.err && df->vkCmdBlitImage && rc > 0u) {
                df->vkCmdBlitImage(cmd, si, (VkImageLayout)sl, di, (VkImageLayout)dl, rc, regs, (VkFilter)flt);
            }
            free(regs);
            break;
        }
        case CMD_BLIT_IMAGE2: {
            VkImage si = VK_NULL_HANDLE, di = VK_NULL_HANDLE;
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &si)) return VK_ERROR_UNKNOWN;
            uint32_t sl = rr_u32(&r);
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &di)) return VK_ERROR_UNKNOWN;
            uint32_t dl = rr_u32(&r);
            uint32_t rc = rr_u32(&r), flt = rr_u32(&r);
            if (rc > VKREM_MAX_COPY_REGIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkImageBlit2 *regs2 = rc ? (VkImageBlit2 *)calloc(rc, sizeof(VkImageBlit2)) : NULL;
            VkImageBlit *regs1 = rc ? (VkImageBlit *)calloc(rc, sizeof(VkImageBlit)) : NULL;
            if (rc && (!regs2 || !regs1)) { free(regs2); free(regs1); return VK_ERROR_OUT_OF_HOST_MEMORY; }
            for (uint32_t i = 0u; i < rc; ++i) {
                rr_read(&r, &regs1[i], sizeof(VkImageBlit));
                regs2[i].sType = VK_STRUCTURE_TYPE_IMAGE_BLIT_2;
                regs2[i].srcSubresource = regs1[i].srcSubresource;
                regs2[i].srcOffsets[0] = regs1[i].srcOffsets[0];
                regs2[i].srcOffsets[1] = regs1[i].srcOffsets[1];
                regs2[i].dstSubresource = regs1[i].dstSubresource;
                regs2[i].dstOffsets[0] = regs1[i].dstOffsets[0];
                regs2[i].dstOffsets[1] = regs1[i].dstOffsets[1];
            }
            if (!r.err && rc > 0u) {
                if (df->vkCmdBlitImage2KHR) {
                    VkBlitImageInfo2 info = {
                        .sType = VK_STRUCTURE_TYPE_BLIT_IMAGE_INFO_2,
                        .srcImage = si, .srcImageLayout = (VkImageLayout)sl,
                        .dstImage = di, .dstImageLayout = (VkImageLayout)dl,
                        .regionCount = rc, .pRegions = regs2, .filter = (VkFilter)flt,
                    };
                    df->vkCmdBlitImage2KHR(cmd, &info);
                } else if (df->vkCmdBlitImage) {
                    df->vkCmdBlitImage(cmd, si, (VkImageLayout)sl, di, (VkImageLayout)dl, rc, regs1, (VkFilter)flt);
                }
            }
            free(regs2);
            free(regs1);
            break;
        }
        case CMD_COPY_BUFFER_TO_IMAGE: {
            VkBuffer sb = VK_NULL_HANDLE;
            VkImage di = VK_NULL_HANDLE;
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &sb) || !cmd_lookup_img(s, hd->id, rr_u64(&r), &di)) {
                return VK_ERROR_UNKNOWN;
            }
            uint32_t dl = rr_u32(&r), rc = rr_u32(&r);
            if (rc > VKREM_MAX_COPY_REGIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBufferImageCopy *regs = rc ? (VkBufferImageCopy *)malloc((size_t)rc * sizeof(VkBufferImageCopy)) : NULL;
            if (rc && !regs) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (rc) rr_read(&r, regs, (size_t)rc * sizeof(VkBufferImageCopy));
            if (!r.err && df->vkCmdCopyBufferToImage && rc > 0u) {
                df->vkCmdCopyBufferToImage(cmd, sb, di, (VkImageLayout)dl, rc, regs);
            }
            free(regs);
            break;
        }
        case CMD_COPY_BUFFER_TO_IMAGE2: {
            VkBuffer sb = VK_NULL_HANDLE;
            VkImage di = VK_NULL_HANDLE;
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &sb) || !cmd_lookup_img(s, hd->id, rr_u64(&r), &di)) {
                return VK_ERROR_UNKNOWN;
            }
            uint32_t dl = rr_u32(&r), rc = rr_u32(&r);
            if (rc > VKREM_MAX_COPY_REGIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBufferImageCopy2 *regs2 = rc ? (VkBufferImageCopy2 *)calloc(rc, sizeof(VkBufferImageCopy2)) : NULL;
            VkBufferImageCopy *regs1 = rc ? (VkBufferImageCopy *)calloc(rc, sizeof(VkBufferImageCopy)) : NULL;
            if (rc && (!regs2 || !regs1)) { free(regs2); free(regs1); return VK_ERROR_OUT_OF_HOST_MEMORY; }
            for (uint32_t i = 0u; i < rc; ++i) {
                rr_read(&r, &regs1[i], sizeof(VkBufferImageCopy));
                regs2[i].sType = VK_STRUCTURE_TYPE_BUFFER_IMAGE_COPY_2;
                regs2[i].bufferOffset = regs1[i].bufferOffset;
                regs2[i].bufferRowLength = regs1[i].bufferRowLength;
                regs2[i].bufferImageHeight = regs1[i].bufferImageHeight;
                regs2[i].imageSubresource = regs1[i].imageSubresource;
                regs2[i].imageOffset = regs1[i].imageOffset;
                regs2[i].imageExtent = regs1[i].imageExtent;
            }
            if (!r.err && rc > 0u) {
                if (df->vkCmdCopyBufferToImage2KHR) {
                    VkCopyBufferToImageInfo2 info = {
                        .sType = VK_STRUCTURE_TYPE_COPY_BUFFER_TO_IMAGE_INFO_2,
                        .srcBuffer = sb, .dstImage = di,
                        .dstImageLayout = (VkImageLayout)dl,
                        .regionCount = rc, .pRegions = regs2,
                    };
                    df->vkCmdCopyBufferToImage2KHR(cmd, &info);
                } else if (df->vkCmdCopyBufferToImage) {
                    df->vkCmdCopyBufferToImage(cmd, sb, di, (VkImageLayout)dl, rc, regs1);
                }
            }
            free(regs2);
            free(regs1);
            break;
        }
        case CMD_COPY_IMAGE_TO_BUFFER: {
            VkImage si = VK_NULL_HANDLE;
            VkBuffer db = VK_NULL_HANDLE;
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &si)) return VK_ERROR_UNKNOWN;
            uint32_t sl = rr_u32(&r);
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &db)) return VK_ERROR_UNKNOWN;
            uint32_t rc = rr_u32(&r);
            if (rc > VKREM_MAX_COPY_REGIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBufferImageCopy *regs = rc ? (VkBufferImageCopy *)malloc((size_t)rc * sizeof(VkBufferImageCopy)) : NULL;
            if (rc && !regs) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (rc) rr_read(&r, regs, (size_t)rc * sizeof(VkBufferImageCopy));
            if (!r.err && df->vkCmdCopyImageToBuffer && rc > 0u) {
                df->vkCmdCopyImageToBuffer(cmd, si, (VkImageLayout)sl, db, rc, regs);
            }
            free(regs);
            break;
        }
        case CMD_COPY_IMAGE_TO_BUFFER2: {
            VkImage si = VK_NULL_HANDLE;
            VkBuffer db = VK_NULL_HANDLE;
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &si)) return VK_ERROR_UNKNOWN;
            uint32_t sl = rr_u32(&r);
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &db)) return VK_ERROR_UNKNOWN;
            uint32_t rc = rr_u32(&r);
            if (rc > VKREM_MAX_COPY_REGIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBufferImageCopy2 *regs2 = rc ? (VkBufferImageCopy2 *)calloc(rc, sizeof(VkBufferImageCopy2)) : NULL;
            VkBufferImageCopy *regs1 = rc ? (VkBufferImageCopy *)calloc(rc, sizeof(VkBufferImageCopy)) : NULL;
            if (rc && (!regs2 || !regs1)) { free(regs2); free(regs1); return VK_ERROR_OUT_OF_HOST_MEMORY; }
            for (uint32_t i = 0u; i < rc; ++i) {
                rr_read(&r, &regs1[i], sizeof(VkBufferImageCopy));
                regs2[i].sType = VK_STRUCTURE_TYPE_BUFFER_IMAGE_COPY_2;
                regs2[i].bufferOffset = regs1[i].bufferOffset;
                regs2[i].bufferRowLength = regs1[i].bufferRowLength;
                regs2[i].bufferImageHeight = regs1[i].bufferImageHeight;
                regs2[i].imageSubresource = regs1[i].imageSubresource;
                regs2[i].imageOffset = regs1[i].imageOffset;
                regs2[i].imageExtent = regs1[i].imageExtent;
            }
            if (!r.err && rc > 0u) {
                if (df->vkCmdCopyImageToBuffer2KHR) {
                    VkCopyImageToBufferInfo2 info = {
                        .sType = VK_STRUCTURE_TYPE_COPY_IMAGE_TO_BUFFER_INFO_2,
                        .srcImage = si, .srcImageLayout = (VkImageLayout)sl,
                        .dstBuffer = db, .regionCount = rc, .pRegions = regs2,
                    };
                    df->vkCmdCopyImageToBuffer2KHR(cmd, &info);
                } else if (df->vkCmdCopyImageToBuffer) {
                    df->vkCmdCopyImageToBuffer(cmd, si, (VkImageLayout)sl, db, rc, regs1);
                }
            }
            free(regs2);
            free(regs1);
            break;
        }
        case CMD_RESOLVE_IMAGE: {
            VkImage si = VK_NULL_HANDLE, di = VK_NULL_HANDLE;
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &si)) return VK_ERROR_UNKNOWN;
            uint32_t sl = rr_u32(&r);
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &di)) return VK_ERROR_UNKNOWN;
            uint32_t dl = rr_u32(&r);
            uint32_t rc = rr_u32(&r);
            if (rc > VKREM_MAX_COPY_REGIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkImageResolve *regs = rc ? (VkImageResolve *)malloc((size_t)rc * sizeof(VkImageResolve)) : NULL;
            if (rc && !regs) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (rc) rr_read(&r, regs, (size_t)rc * sizeof(VkImageResolve));
            if (!r.err && df->vkCmdResolveImage && rc > 0u) {
                df->vkCmdResolveImage(cmd, si, (VkImageLayout)sl, di, (VkImageLayout)dl, rc, regs);
            }
            free(regs);
            break;
        }
        case CMD_RESOLVE_IMAGE2: {
            VkImage si = VK_NULL_HANDLE, di = VK_NULL_HANDLE;
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &si)) return VK_ERROR_UNKNOWN;
            uint32_t sl = rr_u32(&r);
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &di)) return VK_ERROR_UNKNOWN;
            uint32_t dl = rr_u32(&r);
            uint32_t rc = rr_u32(&r);
            if (rc > VKREM_MAX_COPY_REGIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkImageResolve2 *regs2 = rc ? (VkImageResolve2 *)calloc(rc, sizeof(VkImageResolve2)) : NULL;
            VkImageResolve *regs1 = rc ? (VkImageResolve *)calloc(rc, sizeof(VkImageResolve)) : NULL;
            if (rc && (!regs2 || !regs1)) { free(regs2); free(regs1); return VK_ERROR_OUT_OF_HOST_MEMORY; }
            for (uint32_t i = 0u; i < rc; ++i) {
                rr_read(&r, &regs1[i], sizeof(VkImageResolve));
                regs2[i].sType = VK_STRUCTURE_TYPE_IMAGE_RESOLVE_2;
                regs2[i].srcSubresource = regs1[i].srcSubresource;
                regs2[i].srcOffset = regs1[i].srcOffset;
                regs2[i].dstSubresource = regs1[i].dstSubresource;
                regs2[i].dstOffset = regs1[i].dstOffset;
                regs2[i].extent = regs1[i].extent;
            }
            if (!r.err && rc > 0u) {
                if (df->vkCmdResolveImage2KHR) {
                    VkResolveImageInfo2 info = {
                        .sType = VK_STRUCTURE_TYPE_RESOLVE_IMAGE_INFO_2,
                        .srcImage = si, .srcImageLayout = (VkImageLayout)sl,
                        .dstImage = di, .dstImageLayout = (VkImageLayout)dl,
                        .regionCount = rc, .pRegions = regs2,
                    };
                    df->vkCmdResolveImage2KHR(cmd, &info);
                } else if (df->vkCmdResolveImage) {
                    df->vkCmdResolveImage(cmd, si, (VkImageLayout)sl, di, (VkImageLayout)dl, rc, regs1);
                }
            }
            free(regs2);
            free(regs1);
            break;
        }
        case CMD_CLEAR_COLOR_IMAGE: {
            VkImage img = VK_NULL_HANDLE;
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &img)) return VK_ERROR_UNKNOWN;
            uint32_t lay = rr_u32(&r);
            VkClearColorValue col;
            rr_read(&r, &col, sizeof(col));
            uint32_t rc = rr_u32(&r);
            if (rc > 64u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkImageSubresourceRange rngs[64];
            if (rc > 0u) rr_read(&r, rngs, (size_t)rc * sizeof(VkImageSubresourceRange));
            if (!r.err && df->vkCmdClearColorImage && rc > 0u) {
                df->vkCmdClearColorImage(cmd, img, (VkImageLayout)lay, &col, rc, rngs);
            }
            break;
        }
        case CMD_CLEAR_DEPTH_STENCIL_IMAGE: {
            VkImage img = VK_NULL_HANDLE;
            if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &img)) return VK_ERROR_UNKNOWN;
            uint32_t lay = rr_u32(&r);
            VkClearDepthStencilValue ds;
            rr_read(&r, &ds, sizeof(ds));
            uint32_t rc = rr_u32(&r);
            if (rc > 64u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkImageSubresourceRange rngs[64];
            if (rc > 0u) rr_read(&r, rngs, (size_t)rc * sizeof(VkImageSubresourceRange));
            if (!r.err && df->vkCmdClearDepthStencilImage && rc > 0u) {
                df->vkCmdClearDepthStencilImage(cmd, img, (VkImageLayout)lay, &ds, rc, rngs);
            }
            break;
        }
        case CMD_CLEAR_ATTACHMENTS: {
            uint32_t ac = rr_u32(&r), rc = rr_u32(&r);
            if (ac > VKREM_MAX_ATTACHMENTS || rc > 64u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkClearAttachment atts[VKREM_MAX_ATTACHMENTS];
            VkClearRect rects[64];
            if (ac > 0u) rr_read(&r, atts, (size_t)ac * sizeof(VkClearAttachment));
            if (rc > 0u) rr_read(&r, rects, (size_t)rc * sizeof(VkClearRect));
            if (!r.err && df->vkCmdClearAttachments && ac > 0u && rc > 0u) {
                df->vkCmdClearAttachments(cmd, ac, atts, rc, rects);
            }
            break;
        }
        case CMD_FILL_BUFFER: {
            VkBuffer buf = VK_NULL_HANDLE;
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &buf)) return VK_ERROR_UNKNOWN;
            uint64_t off = rr_u64(&r), sz = rr_u64(&r);
            uint32_t data = rr_u32(&r);
            if (!r.err && df->vkCmdFillBuffer) df->vkCmdFillBuffer(cmd, buf, off, sz, data);
            break;
        }
        case CMD_UPDATE_BUFFER: {
            VkBuffer buf = VK_NULL_HANDLE;
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &buf)) return VK_ERROR_UNKNOWN;
            uint64_t off = rr_u64(&r), sz = rr_u64(&r);
            if (sz > 65536u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            const uint8_t *p = rr_view(&r, (size_t)sz);
            if (!r.err && df->vkCmdUpdateBuffer && p) df->vkCmdUpdateBuffer(cmd, buf, off, sz, p);
            break;
        }
        case CMD_PIPELINE_BARRIER: {
            uint32_t src_st = rr_u32(&r), dst_st = rr_u32(&r), dep = rr_u32(&r);
            uint32_t mc = rr_u32(&r), bc = rr_u32(&r), ic = rr_u32(&r);
            if (mc > VKREM_MAX_BARRIERS || bc > VKREM_MAX_BARRIERS || ic > VKREM_MAX_BARRIERS) {
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            VkMemoryBarrier mbs[VKREM_MAX_BARRIERS];
            VkBufferMemoryBarrier bbs[VKREM_MAX_BARRIERS];
            VkImageMemoryBarrier ibs[VKREM_MAX_BARRIERS];
            uint64_t b_ids[VKREM_MAX_BARRIERS];
            uint64_t i_ids[VKREM_MAX_BARRIERS];
            for (uint32_t i = 0u; i < mc; ++i) {
                memset(&mbs[i], 0, sizeof(VkMemoryBarrier));
                mbs[i].sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
                mbs[i].srcAccessMask = rr_u32(&r);
                mbs[i].dstAccessMask = rr_u32(&r);
            }
            for (uint32_t i = 0u; i < bc; ++i) {
                memset(&bbs[i], 0, sizeof(VkBufferMemoryBarrier));
                bbs[i].sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
                bbs[i].srcAccessMask = rr_u32(&r);
                bbs[i].dstAccessMask = rr_u32(&r);
                bbs[i].srcQueueFamilyIndex = rr_u32(&r);
                bbs[i].dstQueueFamilyIndex = rr_u32(&r);
                b_ids[i] = rr_u64(&r);
                if (!cmd_lookup_buf(s, hd->id, b_ids[i], &bbs[i].buffer)) return VK_ERROR_UNKNOWN;
                bbs[i].offset = rr_u64(&r);
                bbs[i].size = rr_u64(&r);
            }
            for (uint32_t i = 0u; i < ic; ++i) {
                memset(&ibs[i], 0, sizeof(VkImageMemoryBarrier));
                ibs[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
                ibs[i].srcAccessMask = rr_u32(&r);
                ibs[i].dstAccessMask = rr_u32(&r);
                ibs[i].oldLayout = (VkImageLayout)rr_u32(&r);
                ibs[i].newLayout = (VkImageLayout)rr_u32(&r);
                ibs[i].srcQueueFamilyIndex = rr_u32(&r);
                ibs[i].dstQueueFamilyIndex = rr_u32(&r);
                i_ids[i] = rr_u64(&r);
                if (!cmd_lookup_img(s, hd->id, i_ids[i], &ibs[i].image)) return VK_ERROR_UNKNOWN;
                rr_read(&r, &ibs[i].subresourceRange, sizeof(VkImageSubresourceRange));
            }
            if (!r.err && df->vkCmdPipelineBarrier) {
                if (out_stats && hd->trace_sync) {
                    if (ic > 0u) {
                        for (uint32_t i = 0u; i < ic; ++i) {
                            HostImgMeta im;
                            uint32_t igen = host_meta_lookup_img(hd, i_ids[i], &im) ? im.gen : 0u;
                            HostBarrierDetail bd = {
                                .version = 1u, .kind = 2u,
                                .res_gen = (uint16_t)(igen & 0xFFFFu),
                                .res_id = (uint32_t)(i_ids[i] & 0xFFFFFFFFu),
                                .src_stage = src_st, .dst_stage = dst_st,
                                .src_acc = ibs[i].srcAccessMask, .dst_acc = ibs[i].dstAccessMask,
                                .old_lay = (uint32_t)ibs[i].oldLayout, .new_lay = (uint32_t)ibs[i].newLayout,
                            };
                            host_cmd_detail_append_bar(&out_stats->detail, &bd);
                        }
                    } else if (bc > 0u) {
                        for (uint32_t i = 0u; i < bc; ++i) {
                            HostBarrierDetail bd = {
                                .version = 1u, .kind = 1u,
                                .res_gen = 0u,
                                .res_id = (uint32_t)(b_ids[i] & 0xFFFFFFFFu),
                                .src_stage = src_st, .dst_stage = dst_st,
                                .src_acc = bbs[i].srcAccessMask, .dst_acc = bbs[i].dstAccessMask,
                                .old_lay = 0u, .new_lay = 0u,
                            };
                            host_cmd_detail_append_bar(&out_stats->detail, &bd);
                        }
                    } else if (mc > 0u) {
                        HostBarrierDetail bd = {
                            .version = 1u, .kind = 0u,
                            .src_stage = src_st, .dst_stage = dst_st,
                            .src_acc = mbs[0].srcAccessMask, .dst_acc = mbs[0].dstAccessMask,
                        };
                        host_cmd_detail_append_bar(&out_stats->detail, &bd);
                    } else {
                        HostBarrierDetail bd = {
                            .version = 1u, .kind = 0u,
                            .src_stage = src_st, .dst_stage = dst_st,
                        };
                        host_cmd_detail_append_bar(&out_stats->detail, &bd);
                    }
                }
                df->vkCmdPipelineBarrier(cmd, src_st, dst_st, dep,
                                         mc, mc ? mbs : NULL,
                                         bc, bc ? bbs : NULL,
                                         ic, ic ? ibs : NULL);
            }
            break;
        }
        case CMD_PIPELINE_BARRIER2: {
            uint32_t dep = rr_u32(&r);
            uint32_t mc = rr_u32(&r), bc = rr_u32(&r), ic = rr_u32(&r);
            if (mc > VKREM_MAX_BARRIERS || bc > VKREM_MAX_BARRIERS || ic > VKREM_MAX_BARRIERS) {
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            VkMemoryBarrier2 mbs[VKREM_MAX_BARRIERS];
            VkBufferMemoryBarrier2 bbs[VKREM_MAX_BARRIERS];
            VkImageMemoryBarrier2 ibs[VKREM_MAX_BARRIERS];
            uint64_t b_ids[VKREM_MAX_BARRIERS];
            uint64_t i_ids[VKREM_MAX_BARRIERS];
            for (uint32_t i = 0u; i < mc; ++i) {
                memset(&mbs[i], 0, sizeof(VkMemoryBarrier2));
                mbs[i].sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER_2;
                mbs[i].srcStageMask = rr_u64(&r); mbs[i].srcAccessMask = rr_u64(&r);
                mbs[i].dstStageMask = rr_u64(&r); mbs[i].dstAccessMask = rr_u64(&r);
            }
            for (uint32_t i = 0u; i < bc; ++i) {
                memset(&bbs[i], 0, sizeof(VkBufferMemoryBarrier2));
                bbs[i].sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2;
                bbs[i].srcStageMask = rr_u64(&r); bbs[i].srcAccessMask = rr_u64(&r);
                bbs[i].dstStageMask = rr_u64(&r); bbs[i].dstAccessMask = rr_u64(&r);
                bbs[i].srcQueueFamilyIndex = rr_u32(&r); bbs[i].dstQueueFamilyIndex = rr_u32(&r);
                b_ids[i] = rr_u64(&r);
                if (!cmd_lookup_buf(s, hd->id, b_ids[i], &bbs[i].buffer)) return VK_ERROR_UNKNOWN;
                bbs[i].offset = rr_u64(&r); bbs[i].size = rr_u64(&r);
            }
            for (uint32_t i = 0u; i < ic; ++i) {
                memset(&ibs[i], 0, sizeof(VkImageMemoryBarrier2));
                ibs[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2;
                ibs[i].srcStageMask = rr_u64(&r); ibs[i].srcAccessMask = rr_u64(&r);
                ibs[i].dstStageMask = rr_u64(&r); ibs[i].dstAccessMask = rr_u64(&r);
                ibs[i].oldLayout = (VkImageLayout)rr_u32(&r);
                ibs[i].newLayout = (VkImageLayout)rr_u32(&r);
                ibs[i].srcQueueFamilyIndex = rr_u32(&r); ibs[i].dstQueueFamilyIndex = rr_u32(&r);
                i_ids[i] = rr_u64(&r);
                if (!cmd_lookup_img(s, hd->id, i_ids[i], &ibs[i].image)) return VK_ERROR_UNKNOWN;
                rr_read(&r, &ibs[i].subresourceRange, sizeof(VkImageSubresourceRange));
            }
            VkDependencyInfo di = {
                .sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO,
                .dependencyFlags = dep,
                .memoryBarrierCount = mc, .pMemoryBarriers = mc ? mbs : NULL,
                .bufferMemoryBarrierCount = bc, .pBufferMemoryBarriers = bc ? bbs : NULL,
                .imageMemoryBarrierCount = ic, .pImageMemoryBarriers = ic ? ibs : NULL,
            };
            if (!r.err && (df->vkCmdPipelineBarrier2KHR ||
                           (hd->diag_barrier2_to_barrier1 && df->vkCmdPipelineBarrier))) {
                if (out_stats && hd->trace_sync) {
                    if (ic > 0u) {
                        for (uint32_t i = 0u; i < ic; ++i) {
                            HostImgMeta im;
                            uint32_t igen = host_meta_lookup_img(hd, i_ids[i], &im) ? im.gen : 0u;
                            HostBarrierDetail bd = {
                                .version = 2u, .kind = 2u,
                                .res_gen = (uint16_t)(igen & 0xFFFFu),
                                .res_id = (uint32_t)(i_ids[i] & 0xFFFFFFFFu),
                                .src_stage = ibs[i].srcStageMask, .dst_stage = ibs[i].dstStageMask,
                                .src_acc = ibs[i].srcAccessMask, .dst_acc = ibs[i].dstAccessMask,
                                .old_lay = (uint32_t)ibs[i].oldLayout, .new_lay = (uint32_t)ibs[i].newLayout,
                            };
                            host_cmd_detail_append_bar(&out_stats->detail, &bd);
                        }
                    } else if (bc > 0u) {
                        for (uint32_t i = 0u; i < bc; ++i) {
                            HostBarrierDetail bd = {
                                .version = 2u, .kind = 1u,
                                .res_gen = 0u,
                                .res_id = (uint32_t)(b_ids[i] & 0xFFFFFFFFu),
                                .src_stage = bbs[i].srcStageMask, .dst_stage = bbs[i].dstStageMask,
                                .src_acc = bbs[i].srcAccessMask, .dst_acc = bbs[i].dstAccessMask,
                            };
                            host_cmd_detail_append_bar(&out_stats->detail, &bd);
                        }
                    } else if (mc > 0u) {
                        HostBarrierDetail bd = {
                            .version = 2u, .kind = 0u,
                            .src_stage = mbs[0].srcStageMask, .dst_stage = mbs[0].dstStageMask,
                            .src_acc = mbs[0].srcAccessMask, .dst_acc = mbs[0].dstAccessMask,
                        };
                        host_cmd_detail_append_bar(&out_stats->detail, &bd);
                    }
                }
                if (hd->diag_barrier2_to_barrier1 && df->vkCmdPipelineBarrier) {
                    VkMemoryBarrier m1[VKREM_MAX_BARRIERS];
                    VkBufferMemoryBarrier b1[VKREM_MAX_BARRIERS];
                    VkImageMemoryBarrier i1[VKREM_MAX_BARRIERS];
                    VkPipelineStageFlags src_st = 0u, dst_st = 0u;
                    for (uint32_t i = 0u; i < mc; ++i) {
                        src_st |= host_stage2_to_stage1(mbs[i].srcStageMask);
                        dst_st |= host_stage2_to_stage1(mbs[i].dstStageMask);
                        m1[i].sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
                        m1[i].pNext = NULL;
                        m1[i].srcAccessMask = host_access2_to_access1(mbs[i].srcAccessMask);
                        m1[i].dstAccessMask = host_access2_to_access1(mbs[i].dstAccessMask);
                    }
                    for (uint32_t i = 0u; i < bc; ++i) {
                        src_st |= host_stage2_to_stage1(bbs[i].srcStageMask);
                        dst_st |= host_stage2_to_stage1(bbs[i].dstStageMask);
                        b1[i].sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
                        b1[i].pNext = NULL;
                        b1[i].srcAccessMask = host_access2_to_access1(bbs[i].srcAccessMask);
                        b1[i].dstAccessMask = host_access2_to_access1(bbs[i].dstAccessMask);
                        b1[i].srcQueueFamilyIndex = bbs[i].srcQueueFamilyIndex;
                        b1[i].dstQueueFamilyIndex = bbs[i].dstQueueFamilyIndex;
                        b1[i].buffer = bbs[i].buffer;
                        b1[i].offset = bbs[i].offset;
                        b1[i].size = bbs[i].size;
                    }
                    for (uint32_t i = 0u; i < ic; ++i) {
                        src_st |= host_stage2_to_stage1(ibs[i].srcStageMask);
                        dst_st |= host_stage2_to_stage1(ibs[i].dstStageMask);
                        i1[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
                        i1[i].pNext = NULL;
                        i1[i].srcAccessMask = host_access2_to_access1(ibs[i].srcAccessMask);
                        i1[i].dstAccessMask = host_access2_to_access1(ibs[i].dstAccessMask);
                        i1[i].oldLayout = ibs[i].oldLayout;
                        i1[i].newLayout = ibs[i].newLayout;
                        i1[i].srcQueueFamilyIndex = ibs[i].srcQueueFamilyIndex;
                        i1[i].dstQueueFamilyIndex = ibs[i].dstQueueFamilyIndex;
                        i1[i].image = ibs[i].image;
                        i1[i].subresourceRange = ibs[i].subresourceRange;
                    }
                    if (src_st == 0u) src_st = VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
                    if (dst_st == 0u) dst_st = VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT;
                    df->vkCmdPipelineBarrier(cmd, src_st, dst_st, dep,
                                             mc, mc ? m1 : NULL,
                                             bc, bc ? b1 : NULL,
                                             ic, ic ? i1 : NULL);
                } else {
                    df->vkCmdPipelineBarrier2KHR(cmd, &di);
                }
            }
            break;
        }
        case CMD_SET_EVENT: {
            uint64_t ev_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_EVENT, &ev_raw)) return VK_ERROR_UNKNOWN;
            uint32_t sm = rr_u32(&r);
            if (!r.err && df->vkCmdSetEvent) df->vkCmdSetEvent(cmd, (VkEvent)ev_raw, sm);
            break;
        }
        case CMD_SET_EVENT2: {
            uint64_t ev_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_EVENT, &ev_raw)) return VK_ERROR_UNKNOWN;
            uint32_t dep = rr_u32(&r);
            uint32_t mc = rr_u32(&r), bc = rr_u32(&r), ic = rr_u32(&r);
            if (mc > VKREM_MAX_BARRIERS || bc > VKREM_MAX_BARRIERS || ic > VKREM_MAX_BARRIERS) {
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            VkMemoryBarrier2 mbs[VKREM_MAX_BARRIERS];
            VkBufferMemoryBarrier2 bbs[VKREM_MAX_BARRIERS];
            VkImageMemoryBarrier2 ibs[VKREM_MAX_BARRIERS];
            for (uint32_t i = 0u; i < mc; ++i) {
                memset(&mbs[i], 0, sizeof(VkMemoryBarrier2));
                mbs[i].sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER_2;
                mbs[i].srcStageMask = rr_u64(&r); mbs[i].srcAccessMask = rr_u64(&r);
                mbs[i].dstStageMask = rr_u64(&r); mbs[i].dstAccessMask = rr_u64(&r);
            }
            for (uint32_t i = 0u; i < bc; ++i) {
                memset(&bbs[i], 0, sizeof(VkBufferMemoryBarrier2));
                bbs[i].sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2;
                bbs[i].srcStageMask = rr_u64(&r); bbs[i].srcAccessMask = rr_u64(&r);
                bbs[i].dstStageMask = rr_u64(&r); bbs[i].dstAccessMask = rr_u64(&r);
                bbs[i].srcQueueFamilyIndex = rr_u32(&r); bbs[i].dstQueueFamilyIndex = rr_u32(&r);
                if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &bbs[i].buffer)) return VK_ERROR_UNKNOWN;
                bbs[i].offset = rr_u64(&r); bbs[i].size = rr_u64(&r);
            }
            for (uint32_t i = 0u; i < ic; ++i) {
                memset(&ibs[i], 0, sizeof(VkImageMemoryBarrier2));
                ibs[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2;
                ibs[i].srcStageMask = rr_u64(&r); ibs[i].srcAccessMask = rr_u64(&r);
                ibs[i].dstStageMask = rr_u64(&r); ibs[i].dstAccessMask = rr_u64(&r);
                ibs[i].oldLayout = (VkImageLayout)rr_u32(&r);
                ibs[i].newLayout = (VkImageLayout)rr_u32(&r);
                ibs[i].srcQueueFamilyIndex = rr_u32(&r); ibs[i].dstQueueFamilyIndex = rr_u32(&r);
                if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &ibs[i].image)) return VK_ERROR_UNKNOWN;
                rr_read(&r, &ibs[i].subresourceRange, sizeof(VkImageSubresourceRange));
            }
            VkDependencyInfo di = {
                .sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO,
                .dependencyFlags = dep,
                .memoryBarrierCount = mc, .pMemoryBarriers = mc ? mbs : NULL,
                .bufferMemoryBarrierCount = bc, .pBufferMemoryBarriers = bc ? bbs : NULL,
                .imageMemoryBarrierCount = ic, .pImageMemoryBarriers = ic ? ibs : NULL,
            };
            if (!r.err && df->vkCmdSetEvent2KHR) df->vkCmdSetEvent2KHR(cmd, (VkEvent)ev_raw, &di);
            break;
        }
        case CMD_RESET_EVENT: {
            uint64_t ev_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_EVENT, &ev_raw)) return VK_ERROR_UNKNOWN;
            uint32_t sm = rr_u32(&r);
            if (!r.err && df->vkCmdResetEvent) df->vkCmdResetEvent(cmd, (VkEvent)ev_raw, sm);
            break;
        }
        case CMD_RESET_EVENT2: {
            uint64_t ev_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_EVENT, &ev_raw)) return VK_ERROR_UNKNOWN;
            uint64_t sm = rr_u64(&r);
            if (!r.err && df->vkCmdResetEvent2KHR) df->vkCmdResetEvent2KHR(cmd, (VkEvent)ev_raw, sm);
            break;
        }
        case CMD_WAIT_EVENTS: {
            uint32_t ec = rr_u32(&r);
            uint32_t src_st = rr_u32(&r), dst_st = rr_u32(&r);
            uint32_t mc = rr_u32(&r), bc = rr_u32(&r), ic = rr_u32(&r);
            if (ec > VKREM_MAX_BARRIERS || mc > VKREM_MAX_BARRIERS ||
                bc > VKREM_MAX_BARRIERS || ic > VKREM_MAX_BARRIERS) {
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            VkEvent evs[VKREM_MAX_BARRIERS];
            VkMemoryBarrier mbs[VKREM_MAX_BARRIERS];
            VkBufferMemoryBarrier bbs[VKREM_MAX_BARRIERS];
            VkImageMemoryBarrier ibs[VKREM_MAX_BARRIERS];
            for (uint32_t i = 0u; i < ec; ++i) {
                uint64_t ev_raw = 0u;
                if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_EVENT, &ev_raw)) return VK_ERROR_UNKNOWN;
                evs[i] = (VkEvent)ev_raw;
            }
            for (uint32_t i = 0u; i < mc; ++i) {
                memset(&mbs[i], 0, sizeof(VkMemoryBarrier));
                mbs[i].sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
                mbs[i].srcAccessMask = rr_u32(&r);
                mbs[i].dstAccessMask = rr_u32(&r);
            }
            for (uint32_t i = 0u; i < bc; ++i) {
                memset(&bbs[i], 0, sizeof(VkBufferMemoryBarrier));
                bbs[i].sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
                bbs[i].srcAccessMask = rr_u32(&r);
                bbs[i].dstAccessMask = rr_u32(&r);
                bbs[i].srcQueueFamilyIndex = rr_u32(&r);
                bbs[i].dstQueueFamilyIndex = rr_u32(&r);
                if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &bbs[i].buffer)) return VK_ERROR_UNKNOWN;
                bbs[i].offset = rr_u64(&r);
                bbs[i].size = rr_u64(&r);
            }
            for (uint32_t i = 0u; i < ic; ++i) {
                memset(&ibs[i], 0, sizeof(VkImageMemoryBarrier));
                ibs[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
                ibs[i].srcAccessMask = rr_u32(&r);
                ibs[i].dstAccessMask = rr_u32(&r);
                ibs[i].oldLayout = (VkImageLayout)rr_u32(&r);
                ibs[i].newLayout = (VkImageLayout)rr_u32(&r);
                ibs[i].srcQueueFamilyIndex = rr_u32(&r);
                ibs[i].dstQueueFamilyIndex = rr_u32(&r);
                if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &ibs[i].image)) return VK_ERROR_UNKNOWN;
                rr_read(&r, &ibs[i].subresourceRange, sizeof(VkImageSubresourceRange));
            }
            if (!r.err && df->vkCmdWaitEvents && ec > 0u) {
                df->vkCmdWaitEvents(cmd, ec, evs, src_st, dst_st,
                                    mc, mc ? mbs : NULL,
                                    bc, bc ? bbs : NULL,
                                    ic, ic ? ibs : NULL);
            }
            break;
        }
        case CMD_WAIT_EVENTS2: {
            uint32_t ec = rr_u32(&r);
            if (ec == 0u || ec > VKREM_MAX_BARRIERS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkEvent evs[VKREM_MAX_BARRIERS];
            VkDependencyInfo dis[VKREM_MAX_BARRIERS];
            VkMemoryBarrier2 mbs[VKREM_MAX_BARRIERS];
            VkBufferMemoryBarrier2 bbs[VKREM_MAX_BARRIERS];
            VkImageMemoryBarrier2 ibs[VKREM_MAX_BARRIERS];
            uint32_t mu = 0u, bu = 0u, iu = 0u;
            memset(dis, 0, sizeof(dis));
            for (uint32_t i = 0u; i < ec; ++i) {
                uint64_t ev_raw = 0u;
                if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_EVENT, &ev_raw)) return VK_ERROR_UNKNOWN;
                evs[i] = (VkEvent)ev_raw;
            }
            for (uint32_t i = 0u; i < ec; ++i) {
                dis[i].sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO;
                dis[i].dependencyFlags = rr_u32(&r);
                uint32_t mc = rr_u32(&r), bc = rr_u32(&r), ic = rr_u32(&r);
                if (mc > VKREM_MAX_BARRIERS - mu || bc > VKREM_MAX_BARRIERS - bu || ic > VKREM_MAX_BARRIERS - iu) {
                    return VK_ERROR_OUT_OF_HOST_MEMORY;
                }
                if (mc > 0u) {
                    dis[i].memoryBarrierCount = mc;
                    dis[i].pMemoryBarriers = &mbs[mu];
                    for (uint32_t j = 0u; j < mc; ++j) {
                        memset(&mbs[mu], 0, sizeof(VkMemoryBarrier2));
                        mbs[mu].sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER_2;
                        mbs[mu].srcStageMask = rr_u64(&r); mbs[mu].srcAccessMask = rr_u64(&r);
                        mbs[mu].dstStageMask = rr_u64(&r); mbs[mu].dstAccessMask = rr_u64(&r);
                        mu++;
                    }
                }
                if (bc > 0u) {
                    dis[i].bufferMemoryBarrierCount = bc;
                    dis[i].pBufferMemoryBarriers = &bbs[bu];
                    for (uint32_t j = 0u; j < bc; ++j) {
                        memset(&bbs[bu], 0, sizeof(VkBufferMemoryBarrier2));
                        bbs[bu].sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2;
                        bbs[bu].srcStageMask = rr_u64(&r); bbs[bu].srcAccessMask = rr_u64(&r);
                        bbs[bu].dstStageMask = rr_u64(&r); bbs[bu].dstAccessMask = rr_u64(&r);
                        bbs[bu].srcQueueFamilyIndex = rr_u32(&r); bbs[bu].dstQueueFamilyIndex = rr_u32(&r);
                        if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &bbs[bu].buffer)) return VK_ERROR_UNKNOWN;
                        bbs[bu].offset = rr_u64(&r); bbs[bu].size = rr_u64(&r);
                        bu++;
                    }
                }
                if (ic > 0u) {
                    dis[i].imageMemoryBarrierCount = ic;
                    dis[i].pImageMemoryBarriers = &ibs[iu];
                    for (uint32_t j = 0u; j < ic; ++j) {
                        memset(&ibs[iu], 0, sizeof(VkImageMemoryBarrier2));
                        ibs[iu].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2;
                        ibs[iu].srcStageMask = rr_u64(&r); ibs[iu].srcAccessMask = rr_u64(&r);
                        ibs[iu].dstStageMask = rr_u64(&r); ibs[iu].dstAccessMask = rr_u64(&r);
                        ibs[iu].oldLayout = (VkImageLayout)rr_u32(&r);
                        ibs[iu].newLayout = (VkImageLayout)rr_u32(&r);
                        ibs[iu].srcQueueFamilyIndex = rr_u32(&r); ibs[iu].dstQueueFamilyIndex = rr_u32(&r);
                        if (!cmd_lookup_img(s, hd->id, rr_u64(&r), &ibs[iu].image)) return VK_ERROR_UNKNOWN;
                        rr_read(&r, &ibs[iu].subresourceRange, sizeof(VkImageSubresourceRange));
                        iu++;
                    }
                }
            }
            if (!r.err && df->vkCmdWaitEvents2KHR) {
                df->vkCmdWaitEvents2KHR(cmd, ec, evs, dis);
            }
            break;
        }
        case CMD_BEGIN_QUERY: {
            uint64_t qp_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_QUERY_POOL, &qp_raw)) return VK_ERROR_UNKNOWN;
            uint32_t q = rr_u32(&r), fl = rr_u32(&r);
            if (!r.err && df->vkCmdBeginQuery) df->vkCmdBeginQuery(cmd, (VkQueryPool)qp_raw, q, fl);
            break;
        }
        case CMD_END_QUERY: {
            uint64_t qp_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_QUERY_POOL, &qp_raw)) return VK_ERROR_UNKNOWN;
            uint32_t q = rr_u32(&r);
            if (!r.err && df->vkCmdEndQuery) df->vkCmdEndQuery(cmd, (VkQueryPool)qp_raw, q);
            break;
        }
        case CMD_RESET_QUERY_POOL: {
            uint64_t qp_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_QUERY_POOL, &qp_raw)) return VK_ERROR_UNKNOWN;
            uint32_t fq = rr_u32(&r), qc = rr_u32(&r);
            if (!r.err && df->vkCmdResetQueryPool) df->vkCmdResetQueryPool(cmd, (VkQueryPool)qp_raw, fq, qc);
            break;
        }
        case CMD_WRITE_TIMESTAMP: {
            uint32_t st = rr_u32(&r);
            uint64_t qp_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_QUERY_POOL, &qp_raw)) return VK_ERROR_UNKNOWN;
            uint32_t q = rr_u32(&r);
            if (!r.err && df->vkCmdWriteTimestamp) {
                df->vkCmdWriteTimestamp(cmd, (VkPipelineStageFlagBits)st, (VkQueryPool)qp_raw, q);
            }
            break;
        }
        case CMD_WRITE_TIMESTAMP2: {
            uint64_t st = rr_u64(&r);
            uint64_t qp_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_QUERY_POOL, &qp_raw)) return VK_ERROR_UNKNOWN;
            uint32_t q = rr_u32(&r);
            if (!r.err && df->vkCmdWriteTimestamp2KHR) {
                df->vkCmdWriteTimestamp2KHR(cmd, st, (VkQueryPool)qp_raw, q);
            }
            break;
        }
        case CMD_COPY_QUERY_POOL_RESULTS: {
            uint64_t qp_raw = 0u;
            VkBuffer db = VK_NULL_HANDLE;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_QUERY_POOL, &qp_raw)) return VK_ERROR_UNKNOWN;
            uint32_t fq = rr_u32(&r), qc = rr_u32(&r);
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &db)) return VK_ERROR_UNKNOWN;
            uint64_t off = rr_u64(&r), st = rr_u64(&r);
            uint32_t fl = rr_u32(&r);
            if (!r.err && df->vkCmdCopyQueryPoolResults) {
                df->vkCmdCopyQueryPoolResults(cmd, (VkQueryPool)qp_raw, fq, qc, db, off, st, fl);
            }
            break;
        }
        case CMD_EXECUTE_COMMANDS: {
            uint32_t cnt = rr_u32(&r);
            if (cnt > 64u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkCommandBuffer cbs[64];
            for (uint32_t i = 0u; i < cnt; ++i) {
                uint64_t cb_raw = 0u;
                if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_COMMAND_BUFFER, &cb_raw)) {
                    return VK_ERROR_UNKNOWN;
                }
                cbs[i] = (VkCommandBuffer)(uintptr_t)cb_raw;
            }
            if (!r.err && df->vkCmdExecuteCommands && cnt > 0u) df->vkCmdExecuteCommands(cmd, cnt, cbs);
            break;
        }
        case CMD_BIND_XFB_BUFFERS: {
            uint32_t fb = rr_u32(&r), cnt = rr_u32(&r), has_sz = rr_u32(&r);
            if (cnt > 16u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBuffer bufs[16];
            VkDeviceSize offs[16], szs[16];
            for (uint32_t i = 0u; i < cnt; ++i) {
                if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &bufs[i])) return VK_ERROR_UNKNOWN;
                offs[i] = rr_u64(&r);
                szs[i] = has_sz ? rr_u64(&r) : 0u;
            }
            if (!r.err && df->vkCmdBindTransformFeedbackBuffersEXT && cnt > 0u) {
                df->vkCmdBindTransformFeedbackBuffersEXT(cmd, fb, cnt, bufs, offs, has_sz ? szs : NULL);
            }
            break;
        }
        case CMD_BEGIN_XFB: {
            uint32_t fc = rr_u32(&r), cnt = rr_u32(&r), has_cb = rr_u32(&r), has_co = rr_u32(&r);
            if (cnt > 16u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBuffer cbufs[16];
            VkDeviceSize coffs[16];
            for (uint32_t i = 0u; i < cnt; ++i) {
                if (has_cb) {
                    if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &cbufs[i])) return VK_ERROR_UNKNOWN;
                } else {
                    cbufs[i] = VK_NULL_HANDLE;
                }
                coffs[i] = has_co ? rr_u64(&r) : 0u;
            }
            if (!r.err && df->vkCmdBeginTransformFeedbackEXT) {
                df->vkCmdBeginTransformFeedbackEXT(cmd, fc, cnt, has_cb ? cbufs : NULL, has_co ? coffs : NULL);
            }
            break;
        }
        case CMD_END_XFB: {
            uint32_t fc = rr_u32(&r), cnt = rr_u32(&r), has_cb = rr_u32(&r), has_co = rr_u32(&r);
            if (cnt > 16u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBuffer cbufs[16];
            VkDeviceSize coffs[16];
            for (uint32_t i = 0u; i < cnt; ++i) {
                if (has_cb) {
                    if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &cbufs[i])) return VK_ERROR_UNKNOWN;
                } else {
                    cbufs[i] = VK_NULL_HANDLE;
                }
                coffs[i] = has_co ? rr_u64(&r) : 0u;
            }
            if (!r.err && df->vkCmdEndTransformFeedbackEXT) {
                df->vkCmdEndTransformFeedbackEXT(cmd, fc, cnt, has_cb ? cbufs : NULL, has_co ? coffs : NULL);
            }
            break;
        }
        case CMD_BEGIN_QUERY_INDEXED: {
            uint64_t qp_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_QUERY_POOL, &qp_raw)) return VK_ERROR_UNKNOWN;
            uint32_t q = rr_u32(&r), fl = rr_u32(&r), idx = rr_u32(&r);
            if (!r.err && df->vkCmdBeginQueryIndexedEXT) {
                df->vkCmdBeginQueryIndexedEXT(cmd, (VkQueryPool)qp_raw, q, fl, idx);
            }
            break;
        }
        case CMD_END_QUERY_INDEXED: {
            uint64_t qp_raw = 0u;
            if (!cmd_lookup_handle(s, hd->id, rr_u64(&r), UML_VK_HT_QUERY_POOL, &qp_raw)) return VK_ERROR_UNKNOWN;
            uint32_t q = rr_u32(&r), idx = rr_u32(&r);
            if (!r.err && df->vkCmdEndQueryIndexedEXT) {
                df->vkCmdEndQueryIndexedEXT(cmd, (VkQueryPool)qp_raw, q, idx);
            }
            break;
        }
        case CMD_DRAW_INDIRECT_BYTE_COUNT: {
            uint32_t ic = rr_u32(&r), fi = rr_u32(&r);
            VkBuffer cb = VK_NULL_HANDLE;
            if (!cmd_lookup_buf(s, hd->id, rr_u64(&r), &cb)) return VK_ERROR_UNKNOWN;
            uint64_t co = rr_u64(&r);
            uint32_t coff = rr_u32(&r), vs = rr_u32(&r);
            if (!r.err && df->vkCmdDrawIndirectByteCountEXT) {
                df->vkCmdDrawIndirectByteCountEXT(cmd, ic, fi, cb, co, coff, vs);
            }
            break;
        }
        default:
            return VK_ERROR_UNKNOWN;
        }
    }
    if (r.err) return VK_ERROR_UNKNOWN;
    if (out_fail_op) *out_fail_op = 0u;
    if (out_fail_offset) *out_fail_offset = 0u;
    return VK_SUCCESS;
}
