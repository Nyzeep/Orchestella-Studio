// Included by vk_remote_host.c — replays a batched command buffer stream on the Host VkDevice.

static VkResult host_replay_cmd_stream(HostSession *s, HostDevice *hd, VkCommandBuffer cmd,
                                       const uint8_t *stream, size_t stream_len) {
    RemReader r;
    rr_init(&r, stream, stream_len);
    HostDevFns *df = &hd->fn;

    while (r.pos < r.len && !r.err) {
        uint32_t op = rr_u32(&r);
        if (r.err) break;
        switch (op) {
        case CMD_BEGIN_RENDER_PASS: {
            uint64_t rp_id = rr_u64(&r);
            uint64_t fb_id = rr_u64(&r);
            VkRect2D area;
            rr_read(&r, &area, sizeof(area));
            uint32_t cv_cnt = rr_u32(&r);
            uint32_t contents = rr_u32(&r);
            uint32_t has_imageless = rr_u32(&r);
            VkClearValue *cvs = NULL;
            if (cv_cnt > 0) {
                if (cv_cnt > 64) return VK_ERROR_FORMAT_NOT_SUPPORTED;
                cvs = (VkClearValue *)malloc(cv_cnt * sizeof(VkClearValue));
                rr_read(&r, cvs, cv_cnt * sizeof(VkClearValue));
            }
            VkRenderPassAttachmentBeginInfo att_bi = {
                .sType = VK_STRUCTURE_TYPE_RENDER_PASS_ATTACHMENT_BEGIN_INFO,
            };
            VkImageView *att_views = NULL;
            if (has_imageless) {
                uint32_t vc = rr_u32(&r);
                if (vc > 64) { free(cvs); return VK_ERROR_FORMAT_NOT_SUPPORTED; }
                att_views = (VkImageView *)malloc(vc * sizeof(VkImageView));
                for (uint32_t i = 0; i < vc; ++i) {
                    att_views[i] = (VkImageView)ht_get(s, rr_u64(&r));
                }
                att_bi.attachmentCount = vc;
                att_bi.pAttachments = att_views;
            }
            VkRenderPassBeginInfo rpbi = {
                .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
                .pNext = has_imageless ? &att_bi : NULL,
                .renderPass = (VkRenderPass)ht_get(s, rp_id),
                .framebuffer = (VkFramebuffer)ht_get(s, fb_id),
                .renderArea = area,
                .clearValueCount = cv_cnt,
                .pClearValues = cvs,
            };
            if (!r.err) df->vkCmdBeginRenderPass(cmd, &rpbi, (VkSubpassContents)contents);
            free(att_views);
            free(cvs);
            break;
        }
        case CMD_NEXT_SUBPASS: {
            uint32_t contents = rr_u32(&r);
            if (!r.err) df->vkCmdNextSubpass(cmd, (VkSubpassContents)contents);
            break;
        }
        case CMD_END_RENDER_PASS: {
            df->vkCmdEndRenderPass(cmd);
            break;
        }
        case CMD_BIND_PIPELINE: {
            uint32_t bp = rr_u32(&r);
            uint64_t pipe_id = rr_u64(&r);
            if (!r.err) df->vkCmdBindPipeline(cmd, (VkPipelineBindPoint)bp, (VkPipeline)ht_get(s, pipe_id));
            break;
        }
        case CMD_BIND_VERTEX_BUFFERS: {
            uint32_t first = rr_u32(&r);
            uint32_t cnt = rr_u32(&r);
            if (cnt > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBuffer bufs[64];
            VkDeviceSize offs[64];
            for (uint32_t i = 0; i < cnt; ++i) {
                bufs[i] = (VkBuffer)ht_get(s, rr_u64(&r));
                offs[i] = rr_u64(&r);
            }
            if (!r.err) df->vkCmdBindVertexBuffers(cmd, first, cnt, bufs, offs);
            break;
        }
        case CMD_BIND_VERTEX_BUFFERS2: {
            uint32_t first = rr_u32(&r);
            uint32_t cnt = rr_u32(&r);
            uint32_t has_sizes = rr_u32(&r);
            uint32_t has_strides = rr_u32(&r);
            if (cnt > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBuffer bufs[64];
            VkDeviceSize offs[64], sizes[64], strides[64];
            for (uint32_t i = 0; i < cnt; ++i) {
                bufs[i] = (VkBuffer)ht_get(s, rr_u64(&r));
                offs[i] = rr_u64(&r);
                sizes[i] = has_sizes ? rr_u64(&r) : 0;
                strides[i] = has_strides ? rr_u64(&r) : 0;
            }
            if (!r.err) {
                if (df->vkCmdBindVertexBuffers2EXT) {
                    df->vkCmdBindVertexBuffers2EXT(cmd, first, cnt, bufs, offs,
                                                   has_sizes ? sizes : NULL,
                                                   has_strides ? strides : NULL);
                } else {
                    df->vkCmdBindVertexBuffers(cmd, first, cnt, bufs, offs);
                }
            }
            break;
        }
        case CMD_BIND_INDEX_BUFFER: {
            uint64_t buf_id = rr_u64(&r);
            uint64_t off = rr_u64(&r);
            uint32_t itype = rr_u32(&r);
            if (!r.err) df->vkCmdBindIndexBuffer(cmd, (VkBuffer)ht_get(s, buf_id), off, (VkIndexType)itype);
            break;
        }
        case CMD_BIND_DESC_SETS: {
            uint32_t bp = rr_u32(&r);
            uint64_t layout_id = rr_u64(&r);
            uint32_t first = rr_u32(&r);
            uint32_t set_cnt = rr_u32(&r);
            uint32_t dyn_cnt = rr_u32(&r);
            if (set_cnt > 32 || dyn_cnt > 128) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkDescriptorSet sets[32];
            uint32_t dyns[128];
            for (uint32_t i = 0; i < set_cnt; ++i) sets[i] = (VkDescriptorSet)ht_get(s, rr_u64(&r));
            for (uint32_t i = 0; i < dyn_cnt; ++i) dyns[i] = rr_u32(&r);
            if (!r.err) {
                df->vkCmdBindDescriptorSets(cmd, (VkPipelineBindPoint)bp,
                                            (VkPipelineLayout)ht_get(s, layout_id),
                                            first, set_cnt, sets, dyn_cnt, dyn_cnt ? dyns : NULL);
            }
            break;
        }
        case CMD_PUSH_CONSTANTS: {
            uint64_t layout_id = rr_u64(&r);
            uint32_t stages = rr_u32(&r);
            uint32_t offset = rr_u32(&r);
            uint32_t size = rr_u32(&r);
            const uint8_t *vals = rr_view(&r, size);
            if (!r.err) {
                df->vkCmdPushConstants(cmd, (VkPipelineLayout)ht_get(s, layout_id),
                                       (VkShaderStageFlags)stages, offset, size, vals);
            }
            break;
        }
        case CMD_PUSH_DESC_SET: {
            uint32_t bp = rr_u32(&r);
            uint64_t layout_id = rr_u64(&r);
            uint32_t set_idx = rr_u32(&r);
            uint32_t wcnt = rr_u32(&r);
            if (wcnt > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkWriteDescriptorSet writes[64];
            VkDescriptorImageInfo img_infos[256];
            VkDescriptorBufferInfo buf_infos[256];
            VkBufferView tex_views[256];
            uint32_t img_used = 0, buf_used = 0, tex_used = 0;
            memset(writes, 0, sizeof(writes));
            for (uint32_t i = 0; i < wcnt; ++i) {
                writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
                writes[i].dstSet = VK_NULL_HANDLE;
                writes[i].dstBinding = rr_u32(&r);
                writes[i].dstArrayElement = rr_u32(&r);
                writes[i].descriptorCount = rr_u32(&r);
                writes[i].descriptorType = (VkDescriptorType)rr_u32(&r);
                uint32_t kind = rr_u32(&r); // 1=img, 2=buf, 3=texel
                uint32_t dc = writes[i].descriptorCount;
                if (kind == 1 && img_used + dc <= 256) {
                    writes[i].pImageInfo = &img_infos[img_used];
                    for (uint32_t j = 0; j < dc; ++j) {
                        img_infos[img_used].sampler = (VkSampler)ht_get(s, rr_u64(&r));
                        img_infos[img_used].imageView = (VkImageView)ht_get(s, rr_u64(&r));
                        img_infos[img_used].imageLayout = (VkImageLayout)rr_u32(&r);
                        img_used++;
                    }
                } else if (kind == 2 && buf_used + dc <= 256) {
                    writes[i].pBufferInfo = &buf_infos[buf_used];
                    for (uint32_t j = 0; j < dc; ++j) {
                        buf_infos[buf_used].buffer = (VkBuffer)ht_get(s, rr_u64(&r));
                        buf_infos[buf_used].offset = rr_u64(&r);
                        buf_infos[buf_used].range = rr_u64(&r);
                        buf_used++;
                    }
                } else if (kind == 3 && tex_used + dc <= 256) {
                    writes[i].pTexelBufferView = &tex_views[tex_used];
                    for (uint32_t j = 0; j < dc; ++j) {
                        tex_views[tex_used++] = (VkBufferView)ht_get(s, rr_u64(&r));
                    }
                } else {
                    return VK_ERROR_OUT_OF_HOST_MEMORY;
                }
            }
            if (!r.err && df->vkCmdPushDescriptorSetKHR) {
                df->vkCmdPushDescriptorSetKHR(cmd, (VkPipelineBindPoint)bp,
                                              (VkPipelineLayout)ht_get(s, layout_id),
                                              set_idx, wcnt, writes);
            }
            break;
        }
        case CMD_SET_VIEWPORT: {
            uint32_t first = rr_u32(&r);
            uint32_t cnt = rr_u32(&r);
            if (cnt > 32) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkViewport vps[32];
            rr_read(&r, vps, cnt * sizeof(VkViewport));
            if (!r.err) df->vkCmdSetViewport(cmd, first, cnt, vps);
            break;
        }
        case CMD_SET_SCISSOR: {
            uint32_t first = rr_u32(&r);
            uint32_t cnt = rr_u32(&r);
            if (cnt > 32) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkRect2D scs[32];
            rr_read(&r, scs, cnt * sizeof(VkRect2D));
            if (!r.err) df->vkCmdSetScissor(cmd, first, cnt, scs);
            break;
        }
        case CMD_SET_LINE_WIDTH: {
            float w = rr_f32(&r);
            if (!r.err) df->vkCmdSetLineWidth(cmd, w);
            break;
        }
        case CMD_SET_DEPTH_BIAS: {
            float c = rr_f32(&r), cl = rr_f32(&r), sl = rr_f32(&r);
            if (!r.err) df->vkCmdSetDepthBias(cmd, c, cl, sl);
            break;
        }
        case CMD_SET_BLEND_CONSTANTS: {
            float bc[4];
            rr_read(&r, bc, sizeof(bc));
            if (!r.err) df->vkCmdSetBlendConstants(cmd, bc);
            break;
        }
        case CMD_SET_DEPTH_BOUNDS: {
            float mn = rr_f32(&r), mx = rr_f32(&r);
            if (!r.err) df->vkCmdSetDepthBounds(cmd, mn, mx);
            break;
        }
        case CMD_SET_STENCIL_COMPARE_MASK: {
            uint32_t fm = rr_u32(&r), m = rr_u32(&r);
            if (!r.err) df->vkCmdSetStencilCompareMask(cmd, fm, m);
            break;
        }
        case CMD_SET_STENCIL_WRITE_MASK: {
            uint32_t fm = rr_u32(&r), m = rr_u32(&r);
            if (!r.err) df->vkCmdSetStencilWriteMask(cmd, fm, m);
            break;
        }
        case CMD_SET_STENCIL_REFERENCE: {
            uint32_t fm = rr_u32(&r), ref = rr_u32(&r);
            if (!r.err) df->vkCmdSetStencilReference(cmd, fm, ref);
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
            if (cnt > 32) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkViewport vps[32];
            rr_read(&r, vps, cnt * sizeof(VkViewport));
            if (!r.err && df->vkCmdSetViewportWithCountEXT) df->vkCmdSetViewportWithCountEXT(cmd, cnt, vps);
            break;
        }
        case CMD_SET_SCISSOR_WITH_COUNT: {
            uint32_t cnt = rr_u32(&r);
            if (cnt > 32) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkRect2D scs[32];
            rr_read(&r, scs, cnt * sizeof(VkRect2D));
            if (!r.err && df->vkCmdSetScissorWithCountEXT) df->vkCmdSetScissorWithCountEXT(cmd, cnt, scs);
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
            if (info.sampleLocationsCount > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkSampleLocationEXT locs[64];
            if (info.sampleLocationsCount) rr_read(&r, locs, info.sampleLocationsCount * sizeof(VkSampleLocationEXT));
            info.pSampleLocations = info.sampleLocationsCount ? locs : NULL;
            if (!r.err && df->vkCmdSetSampleLocationsEXT) df->vkCmdSetSampleLocationsEXT(cmd, &info);
            break;
        }
        case CMD_DRAW: {
            uint32_t vc = rr_u32(&r), ic = rr_u32(&r), fv = rr_u32(&r), fi = rr_u32(&r);
            if (!r.err) df->vkCmdDraw(cmd, vc, ic, fv, fi);
            break;
        }
        case CMD_DRAW_INDEXED: {
            uint32_t ic = rr_u32(&r), inst = rr_u32(&r), fi = rr_u32(&r);
            int32_t vo = rr_i32(&r);
            uint32_t finst = rr_u32(&r);
            if (!r.err) df->vkCmdDrawIndexed(cmd, ic, inst, fi, vo, finst);
            break;
        }
        case CMD_DRAW_INDIRECT: {
            uint64_t bid = rr_u64(&r), off = rr_u64(&r);
            uint32_t dc = rr_u32(&r), st = rr_u32(&r);
            if (!r.err) df->vkCmdDrawIndirect(cmd, (VkBuffer)ht_get(s, bid), off, dc, st);
            break;
        }
        case CMD_DRAW_INDEXED_INDIRECT: {
            uint64_t bid = rr_u64(&r), off = rr_u64(&r);
            uint32_t dc = rr_u32(&r), st = rr_u32(&r);
            if (!r.err) df->vkCmdDrawIndexedIndirect(cmd, (VkBuffer)ht_get(s, bid), off, dc, st);
            break;
        }
        case CMD_DRAW_INDIRECT_COUNT: {
            uint64_t bid = rr_u64(&r), off = rr_u64(&r), cbid = rr_u64(&r), coff = rr_u64(&r);
            uint32_t mdc = rr_u32(&r), st = rr_u32(&r);
            if (!r.err && df->vkCmdDrawIndirectCountKHR) {
                df->vkCmdDrawIndirectCountKHR(cmd, (VkBuffer)ht_get(s, bid), off,
                                              (VkBuffer)ht_get(s, cbid), coff, mdc, st);
            }
            break;
        }
        case CMD_DRAW_INDEXED_INDIRECT_COUNT: {
            uint64_t bid = rr_u64(&r), off = rr_u64(&r), cbid = rr_u64(&r), coff = rr_u64(&r);
            uint32_t mdc = rr_u32(&r), st = rr_u32(&r);
            if (!r.err && df->vkCmdDrawIndexedIndirectCountKHR) {
                df->vkCmdDrawIndexedIndirectCountKHR(cmd, (VkBuffer)ht_get(s, bid), off,
                                                     (VkBuffer)ht_get(s, cbid), coff, mdc, st);
            }
            break;
        }
        case CMD_DISPATCH: {
            uint32_t x = rr_u32(&r), y = rr_u32(&r), z = rr_u32(&r);
            if (!r.err) df->vkCmdDispatch(cmd, x, y, z);
            break;
        }
        case CMD_DISPATCH_BASE: {
            uint32_t bx = rr_u32(&r), by = rr_u32(&r), bz = rr_u32(&r);
            uint32_t x = rr_u32(&r), y = rr_u32(&r), z = rr_u32(&r);
            if (!r.err && df->vkCmdDispatchBase) df->vkCmdDispatchBase(cmd, bx, by, bz, x, y, z);
            break;
        }
        case CMD_DISPATCH_INDIRECT: {
            uint64_t bid = rr_u64(&r), off = rr_u64(&r);
            if (!r.err) df->vkCmdDispatchIndirect(cmd, (VkBuffer)ht_get(s, bid), off);
            break;
        }
        case CMD_COPY_BUFFER: {
            uint64_t sb = rr_u64(&r), db = rr_u64(&r);
            uint32_t rc = rr_u32(&r);
            if (rc > 256) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBufferCopy *regs = (VkBufferCopy *)malloc(rc * sizeof(VkBufferCopy));
            rr_read(&r, regs, rc * sizeof(VkBufferCopy));
            if (!r.err) df->vkCmdCopyBuffer(cmd, (VkBuffer)ht_get(s, sb), (VkBuffer)ht_get(s, db), rc, regs);
            free(regs);
            break;
        }
        case CMD_COPY_IMAGE: {
            uint64_t si = rr_u64(&r); uint32_t sl = rr_u32(&r);
            uint64_t di = rr_u64(&r); uint32_t dl = rr_u32(&r);
            uint32_t rc = rr_u32(&r);
            if (rc > 256) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkImageCopy *regs = (VkImageCopy *)malloc(rc * sizeof(VkImageCopy));
            rr_read(&r, regs, rc * sizeof(VkImageCopy));
            if (!r.err) df->vkCmdCopyImage(cmd, (VkImage)ht_get(s, si), (VkImageLayout)sl,
                                           (VkImage)ht_get(s, di), (VkImageLayout)dl, rc, regs);
            free(regs);
            break;
        }
        case CMD_BLIT_IMAGE: {
            uint64_t si = rr_u64(&r); uint32_t sl = rr_u32(&r);
            uint64_t di = rr_u64(&r); uint32_t dl = rr_u32(&r);
            uint32_t rc = rr_u32(&r); uint32_t flt = rr_u32(&r);
            if (rc > 256) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkImageBlit *regs = (VkImageBlit *)malloc(rc * sizeof(VkImageBlit));
            rr_read(&r, regs, rc * sizeof(VkImageBlit));
            if (!r.err) df->vkCmdBlitImage(cmd, (VkImage)ht_get(s, si), (VkImageLayout)sl,
                                           (VkImage)ht_get(s, di), (VkImageLayout)dl, rc, regs, (VkFilter)flt);
            free(regs);
            break;
        }
        case CMD_COPY_BUFFER_TO_IMAGE: {
            uint64_t sb = rr_u64(&r), di = rr_u64(&r);
            uint32_t dl = rr_u32(&r), rc = rr_u32(&r);
            if (rc > 256) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBufferImageCopy *regs = (VkBufferImageCopy *)malloc(rc * sizeof(VkBufferImageCopy));
            rr_read(&r, regs, rc * sizeof(VkBufferImageCopy));
            if (!r.err) df->vkCmdCopyBufferToImage(cmd, (VkBuffer)ht_get(s, sb), (VkImage)ht_get(s, di),
                                                   (VkImageLayout)dl, rc, regs);
            free(regs);
            break;
        }
        case CMD_COPY_IMAGE_TO_BUFFER: {
            uint64_t si = rr_u64(&r); uint32_t sl = rr_u32(&r);
            uint64_t db = rr_u64(&r); uint32_t rc = rr_u32(&r);
            if (rc > 256) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBufferImageCopy *regs = (VkBufferImageCopy *)malloc(rc * sizeof(VkBufferImageCopy));
            rr_read(&r, regs, rc * sizeof(VkBufferImageCopy));
            if (!r.err) df->vkCmdCopyImageToBuffer(cmd, (VkImage)ht_get(s, si), (VkImageLayout)sl,
                                                   (VkBuffer)ht_get(s, db), rc, regs);
            free(regs);
            break;
        }
        case CMD_RESOLVE_IMAGE: {
            uint64_t si = rr_u64(&r); uint32_t sl = rr_u32(&r);
            uint64_t di = rr_u64(&r); uint32_t dl = rr_u32(&r);
            uint32_t rc = rr_u32(&r);
            if (rc > 256) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkImageResolve *regs = (VkImageResolve *)malloc(rc * sizeof(VkImageResolve));
            rr_read(&r, regs, rc * sizeof(VkImageResolve));
            if (!r.err) df->vkCmdResolveImage(cmd, (VkImage)ht_get(s, si), (VkImageLayout)sl,
                                              (VkImage)ht_get(s, di), (VkImageLayout)dl, rc, regs);
            free(regs);
            break;
        }
        case CMD_CLEAR_COLOR_IMAGE: {
            uint64_t img = rr_u64(&r); uint32_t lay = rr_u32(&r);
            VkClearColorValue col;
            rr_read(&r, &col, sizeof(col));
            uint32_t rc = rr_u32(&r);
            if (rc > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkImageSubresourceRange *rngs = (VkImageSubresourceRange *)malloc(rc * sizeof(VkImageSubresourceRange));
            rr_read(&r, rngs, rc * sizeof(VkImageSubresourceRange));
            if (!r.err) df->vkCmdClearColorImage(cmd, (VkImage)ht_get(s, img), (VkImageLayout)lay, &col, rc, rngs);
            free(rngs);
            break;
        }
        case CMD_CLEAR_DEPTH_STENCIL_IMAGE: {
            uint64_t img = rr_u64(&r); uint32_t lay = rr_u32(&r);
            VkClearDepthStencilValue ds;
            rr_read(&r, &ds, sizeof(ds));
            uint32_t rc = rr_u32(&r);
            if (rc > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkImageSubresourceRange *rngs = (VkImageSubresourceRange *)malloc(rc * sizeof(VkImageSubresourceRange));
            rr_read(&r, rngs, rc * sizeof(VkImageSubresourceRange));
            if (!r.err) df->vkCmdClearDepthStencilImage(cmd, (VkImage)ht_get(s, img), (VkImageLayout)lay, &ds, rc, rngs);
            free(rngs);
            break;
        }
        case CMD_CLEAR_ATTACHMENTS: {
            uint32_t ac = rr_u32(&r), rc = rr_u32(&r);
            if (ac > 32 || rc > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkClearAttachment atts[32];
            VkClearRect rects[64];
            rr_read(&r, atts, ac * sizeof(VkClearAttachment));
            rr_read(&r, rects, rc * sizeof(VkClearRect));
            if (!r.err) df->vkCmdClearAttachments(cmd, ac, atts, rc, rects);
            break;
        }
        case CMD_FILL_BUFFER: {
            uint64_t bid = rr_u64(&r), off = rr_u64(&r), sz = rr_u64(&r);
            uint32_t data = rr_u32(&r);
            if (!r.err) df->vkCmdFillBuffer(cmd, (VkBuffer)ht_get(s, bid), off, sz, data);
            break;
        }
        case CMD_UPDATE_BUFFER: {
            uint64_t bid = rr_u64(&r), off = rr_u64(&r), sz = rr_u64(&r);
            const uint8_t *p = rr_view(&r, (size_t)sz);
            if (!r.err) df->vkCmdUpdateBuffer(cmd, (VkBuffer)ht_get(s, bid), off, sz, p);
            break;
        }
        case CMD_PIPELINE_BARRIER: {
            uint32_t src_st = rr_u32(&r), dst_st = rr_u32(&r), dep = rr_u32(&r);
            uint32_t mc = rr_u32(&r), bc = rr_u32(&r), ic = rr_u32(&r);
            if (mc > 64 || bc > 64 || ic > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkMemoryBarrier mbs[64];
            VkBufferMemoryBarrier bbs[64];
            VkImageMemoryBarrier ibs[64];
            for (uint32_t i = 0; i < mc; ++i) {
                memset(&mbs[i], 0, sizeof(VkMemoryBarrier));
                mbs[i].sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
                mbs[i].srcAccessMask = rr_u32(&r);
                mbs[i].dstAccessMask = rr_u32(&r);
            }
            for (uint32_t i = 0; i < bc; ++i) {
                memset(&bbs[i], 0, sizeof(VkBufferMemoryBarrier));
                bbs[i].sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
                bbs[i].srcAccessMask = rr_u32(&r);
                bbs[i].dstAccessMask = rr_u32(&r);
                bbs[i].srcQueueFamilyIndex = rr_u32(&r);
                bbs[i].dstQueueFamilyIndex = rr_u32(&r);
                bbs[i].buffer = (VkBuffer)ht_get(s, rr_u64(&r));
                bbs[i].offset = rr_u64(&r);
                bbs[i].size = rr_u64(&r);
            }
            for (uint32_t i = 0; i < ic; ++i) {
                memset(&ibs[i], 0, sizeof(VkImageMemoryBarrier));
                ibs[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
                ibs[i].srcAccessMask = rr_u32(&r);
                ibs[i].dstAccessMask = rr_u32(&r);
                ibs[i].oldLayout = (VkImageLayout)rr_u32(&r);
                ibs[i].newLayout = (VkImageLayout)rr_u32(&r);
                ibs[i].srcQueueFamilyIndex = rr_u32(&r);
                ibs[i].dstQueueFamilyIndex = rr_u32(&r);
                ibs[i].image = (VkImage)ht_get(s, rr_u64(&r));
                rr_read(&r, &ibs[i].subresourceRange, sizeof(VkImageSubresourceRange));
            }
            if (!r.err) {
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
            if (mc > 64 || bc > 64 || ic > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkMemoryBarrier2 mbs[64];
            VkBufferMemoryBarrier2 bbs[64];
            VkImageMemoryBarrier2 ibs[64];
            for (uint32_t i = 0; i < mc; ++i) {
                memset(&mbs[i], 0, sizeof(VkMemoryBarrier2));
                mbs[i].sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER_2;
                mbs[i].srcStageMask = rr_u64(&r); mbs[i].srcAccessMask = rr_u64(&r);
                mbs[i].dstStageMask = rr_u64(&r); mbs[i].dstAccessMask = rr_u64(&r);
            }
            for (uint32_t i = 0; i < bc; ++i) {
                memset(&bbs[i], 0, sizeof(VkBufferMemoryBarrier2));
                bbs[i].sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2;
                bbs[i].srcStageMask = rr_u64(&r); bbs[i].srcAccessMask = rr_u64(&r);
                bbs[i].dstStageMask = rr_u64(&r); bbs[i].dstAccessMask = rr_u64(&r);
                bbs[i].srcQueueFamilyIndex = rr_u32(&r); bbs[i].dstQueueFamilyIndex = rr_u32(&r);
                bbs[i].buffer = (VkBuffer)ht_get(s, rr_u64(&r));
                bbs[i].offset = rr_u64(&r); bbs[i].size = rr_u64(&r);
            }
            for (uint32_t i = 0; i < ic; ++i) {
                memset(&ibs[i], 0, sizeof(VkImageMemoryBarrier2));
                ibs[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2;
                ibs[i].srcStageMask = rr_u64(&r); ibs[i].srcAccessMask = rr_u64(&r);
                ibs[i].dstStageMask = rr_u64(&r); ibs[i].dstAccessMask = rr_u64(&r);
                ibs[i].oldLayout = (VkImageLayout)rr_u32(&r);
                ibs[i].newLayout = (VkImageLayout)rr_u32(&r);
                ibs[i].srcQueueFamilyIndex = rr_u32(&r); ibs[i].dstQueueFamilyIndex = rr_u32(&r);
                ibs[i].image = (VkImage)ht_get(s, rr_u64(&r));
                rr_read(&r, &ibs[i].subresourceRange, sizeof(VkImageSubresourceRange));
            }
            VkDependencyInfo di = {
                .sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO,
                .dependencyFlags = dep,
                .memoryBarrierCount = mc, .pMemoryBarriers = mc ? mbs : NULL,
                .bufferMemoryBarrierCount = bc, .pBufferMemoryBarriers = bc ? bbs : NULL,
                .imageMemoryBarrierCount = ic, .pImageMemoryBarriers = ic ? ibs : NULL,
            };
            if (!r.err && df->vkCmdPipelineBarrier2KHR) df->vkCmdPipelineBarrier2KHR(cmd, &di);
            break;
        }
        case CMD_SET_EVENT: {
            uint64_t ev = rr_u64(&r); uint32_t sm = rr_u32(&r);
            if (!r.err) df->vkCmdSetEvent(cmd, (VkEvent)ht_get(s, ev), sm);
            break;
        }
        case CMD_RESET_EVENT: {
            uint64_t ev = rr_u64(&r); uint32_t sm = rr_u32(&r);
            if (!r.err) df->vkCmdResetEvent(cmd, (VkEvent)ht_get(s, ev), sm);
            break;
        }
        case CMD_BEGIN_QUERY: {
            uint64_t qp = rr_u64(&r); uint32_t q = rr_u32(&r), fl = rr_u32(&r);
            if (!r.err) df->vkCmdBeginQuery(cmd, (VkQueryPool)ht_get(s, qp), q, fl);
            break;
        }
        case CMD_END_QUERY: {
            uint64_t qp = rr_u64(&r); uint32_t q = rr_u32(&r);
            if (!r.err) df->vkCmdEndQuery(cmd, (VkQueryPool)ht_get(s, qp), q);
            break;
        }
        case CMD_RESET_QUERY_POOL: {
            uint64_t qp = rr_u64(&r); uint32_t fq = rr_u32(&r), qc = rr_u32(&r);
            if (!r.err) df->vkCmdResetQueryPool(cmd, (VkQueryPool)ht_get(s, qp), fq, qc);
            break;
        }
        case CMD_WRITE_TIMESTAMP: {
            uint32_t st = rr_u32(&r); uint64_t qp = rr_u64(&r); uint32_t q = rr_u32(&r);
            if (!r.err) df->vkCmdWriteTimestamp(cmd, (VkPipelineStageFlagBits)st, (VkQueryPool)ht_get(s, qp), q);
            break;
        }
        case CMD_COPY_QUERY_POOL_RESULTS: {
            uint64_t qp = rr_u64(&r); uint32_t fq = rr_u32(&r), qc = rr_u32(&r);
            uint64_t db = rr_u64(&r), off = rr_u64(&r), st = rr_u64(&r);
            uint32_t fl = rr_u32(&r);
            if (!r.err) {
                df->vkCmdCopyQueryPoolResults(cmd, (VkQueryPool)ht_get(s, qp), fq, qc,
                                              (VkBuffer)ht_get(s, db), off, st, fl);
            }
            break;
        }
        case CMD_EXECUTE_COMMANDS: {
            uint32_t cnt = rr_u32(&r);
            if (cnt > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkCommandBuffer cbs[64];
            for (uint32_t i = 0; i < cnt; ++i) cbs[i] = (VkCommandBuffer)(uintptr_t)ht_get(s, rr_u64(&r));
            if (!r.err) df->vkCmdExecuteCommands(cmd, cnt, cbs);
            break;
        }
        case CMD_BIND_XFB_BUFFERS: {
            uint32_t fb = rr_u32(&r), cnt = rr_u32(&r), has_sz = rr_u32(&r);
            if (cnt > 16) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBuffer bufs[16]; VkDeviceSize offs[16], szs[16];
            for (uint32_t i = 0; i < cnt; ++i) {
                bufs[i] = (VkBuffer)ht_get(s, rr_u64(&r));
                offs[i] = rr_u64(&r);
                szs[i] = has_sz ? rr_u64(&r) : 0;
            }
            if (!r.err && df->vkCmdBindTransformFeedbackBuffersEXT) {
                df->vkCmdBindTransformFeedbackBuffersEXT(cmd, fb, cnt, bufs, offs, has_sz ? szs : NULL);
            }
            break;
        }
        case CMD_BEGIN_XFB: {
            uint32_t fc = rr_u32(&r), cnt = rr_u32(&r), has_cb = rr_u32(&r), has_co = rr_u32(&r);
            if (cnt > 16) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBuffer cbufs[16]; VkDeviceSize coffs[16];
            for (uint32_t i = 0; i < cnt; ++i) {
                cbufs[i] = has_cb ? (VkBuffer)ht_get(s, rr_u64(&r)) : VK_NULL_HANDLE;
                coffs[i] = has_co ? rr_u64(&r) : 0;
            }
            if (!r.err && df->vkCmdBeginTransformFeedbackEXT) {
                df->vkCmdBeginTransformFeedbackEXT(cmd, fc, cnt, has_cb ? cbufs : NULL, has_co ? coffs : NULL);
            }
            break;
        }
        case CMD_END_XFB: {
            uint32_t fc = rr_u32(&r), cnt = rr_u32(&r), has_cb = rr_u32(&r), has_co = rr_u32(&r);
            if (cnt > 16) return VK_ERROR_OUT_OF_HOST_MEMORY;
            VkBuffer cbufs[16]; VkDeviceSize coffs[16];
            for (uint32_t i = 0; i < cnt; ++i) {
                cbufs[i] = has_cb ? (VkBuffer)ht_get(s, rr_u64(&r)) : VK_NULL_HANDLE;
                coffs[i] = has_co ? rr_u64(&r) : 0;
            }
            if (!r.err && df->vkCmdEndTransformFeedbackEXT) {
                df->vkCmdEndTransformFeedbackEXT(cmd, fc, cnt, has_cb ? cbufs : NULL, has_co ? coffs : NULL);
            }
            break;
        }
        case CMD_BEGIN_QUERY_INDEXED: {
            uint64_t qp = rr_u64(&r); uint32_t q = rr_u32(&r), fl = rr_u32(&r), idx = rr_u32(&r);
            if (!r.err && df->vkCmdBeginQueryIndexedEXT) {
                df->vkCmdBeginQueryIndexedEXT(cmd, (VkQueryPool)ht_get(s, qp), q, fl, idx);
            }
            break;
        }
        case CMD_END_QUERY_INDEXED: {
            uint64_t qp = rr_u64(&r); uint32_t q = rr_u32(&r), idx = rr_u32(&r);
            if (!r.err && df->vkCmdEndQueryIndexedEXT) {
                df->vkCmdEndQueryIndexedEXT(cmd, (VkQueryPool)ht_get(s, qp), q, idx);
            }
            break;
        }
        case CMD_DRAW_INDIRECT_BYTE_COUNT: {
            uint32_t ic = rr_u32(&r), fi = rr_u32(&r);
            uint64_t cb = rr_u64(&r), co = rr_u64(&r);
            uint32_t coff = rr_u32(&r), vs = rr_u32(&r);
            if (!r.err && df->vkCmdDrawIndirectByteCountEXT) {
                df->vkCmdDrawIndirectByteCountEXT(cmd, ic, fi, (VkBuffer)ht_get(s, cb), co, coff, vs);
            }
            break;
        }
        default:
            return VK_ERROR_UNKNOWN;
        }
    }
    return r.err ? VK_ERROR_UNKNOWN : VK_SUCCESS;
}
