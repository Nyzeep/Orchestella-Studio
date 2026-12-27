/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Host-side SPIR-V compatibility pass for Qualcomm Adreno Vulkan drivers.
 *
 * Some Adreno Vulkan shader compilers reject valid SPIR-V graphics pipelines
 * whose inter-stage varying Locations are split across non-zero Component
 * decorations (e.g. vec3 @ Component 0 + float @ Component 3, or vec2 @ 0 +
 * vec2 @ 2), failing vkCreateGraphicsPipelines with VK_ERROR_UNKNOWN (-13):
 *   "Error: input slot_33_c<C>_v_loc<L>[_comp<C>] not declared in output from previous stage."
 *
 * This pass symmetrically merges layout-verified split-component varying
 * Locations on BOTH sides of inter-stage boundaries:
 *   - Output variables in Vertex / TessellationEvaluation / Geometry shaders
 *   - Input variables in Fragment shaders
 * Vertex Input (vertex attributes) and Fragment Output (color attachments) are
 * NEVER modified. Every safety invariant is verified before rewriting;
 * otherwise the original SPIR-V is passed through untouched. */

#ifndef UML_VK_SPIRV_INC
#define UML_VK_SPIRV_INC

#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define SPV_MAGIC_NUMBER               0x07230203u
#define SPV_OP_NAME                    5u
#define SPV_OP_EXT_INST                12u
#define SPV_OP_ENTRY_POINT             15u
#define SPV_OP_TYPE_INT                21u
#define SPV_OP_TYPE_FLOAT              22u
#define SPV_OP_TYPE_VECTOR             23u
#define SPV_OP_TYPE_POINTER            32u
#define SPV_OP_CONSTANT                43u
#define SPV_OP_FUNCTION                54u
#define SPV_OP_FUNCTION_CALL           57u
#define SPV_OP_VARIABLE                59u
#define SPV_OP_LOAD                    61u
#define SPV_OP_STORE                   62u
#define SPV_OP_COPY_MEMORY             63u
#define SPV_OP_COPY_MEMORY_SIZED       64u
#define SPV_OP_ACCESS_CHAIN            65u
#define SPV_OP_IN_BOUNDS_ACCESS_CHAIN  66u
#define SPV_OP_PTR_ACCESS_CHAIN        67u
#define SPV_OP_ARRAY_LENGTH            68u
#define SPV_OP_IN_BOUNDS_PTR_AC        70u
#define SPV_OP_DECORATE                71u
#define SPV_OP_GROUP_DECORATE          75u
#define SPV_OP_VECTOR_SHUFFLE          79u
#define SPV_OP_COMPOSITE_EXTRACT       81u
#define SPV_OP_COPY_OBJECT             83u
#define SPV_OP_CONVERT_PTR_TO_U        117u
#define SPV_OP_GENERIC_CAST_TO_PTR     122u
#define SPV_OP_GENERIC_CAST_TO_PTR_EX  123u
#define SPV_OP_BITCAST                 124u
#define SPV_OP_SELECT                  169u
#define SPV_OP_PHI                     245u
#define SPV_OP_DECORATE_ID             332u
#define SPV_OP_PTR_EQUAL               401u
#define SPV_OP_PTR_NOT_EQUAL           402u
#define SPV_OP_PTR_DIFF                403u
#define SPV_OP_DECORATE_STRING         5632u

#define SPV_EXEC_MODEL_VERTEX          0u
#define SPV_EXEC_MODEL_TESS_EVAL       2u
#define SPV_EXEC_MODEL_GEOMETRY        3u
#define SPV_EXEC_MODEL_FRAGMENT        4u

#define SPV_STORAGE_CLASS_INPUT        1u
#define SPV_STORAGE_CLASS_OUTPUT       3u

#define SPV_DEC_NOPERSPECTIVE          13u
#define SPV_DEC_FLAT                   14u
#define SPV_DEC_INVARIANT              15u
#define SPV_DEC_CENTROID               16u
#define SPV_DEC_SAMPLE                 17u
#define SPV_DEC_PATCH                  19u
#define SPV_DEC_LOCATION               30u
#define SPV_DEC_COMPONENT              31u

typedef struct {
    uint32_t id;
    uint32_t op;
    uint32_t signedness;
} SpvScalarType;

typedef struct {
    uint32_t id;
    uint32_t elem_type;
    uint32_t count;
} SpvVecType;

typedef struct {
    uint32_t id;
    uint32_t pointee_type;
} SpvPtrType;

typedef struct {
    uint32_t var_id;
    uint32_t ptr_type;
    uint32_t pointee_type;
    uint32_t scalar_type;
    uint32_t width;
    uint32_t location;
    uint32_t component;
    uint32_t interp_mask;
    bool     has_location;
    bool     has_component;
    bool     in_entry_interface;
    bool     ineligible;
    bool     merged;
    bool     is_keeper;
    uint32_t keeper_id;
    uint32_t merged_vec_type;
    uint32_t merged_scalar_ptr_type;
} SpvIfaceVar;

typedef struct {
    uint32_t op;
    uint32_t a[4];
    uint32_t nargs;
} SpvNewDecl;

typedef struct {
    uint32_t *words;
    size_t    len;
    size_t    cap;
    bool      oom;
} SpvWordBuf;

static void spv_wb_push(SpvWordBuf *b, uint32_t w) {
    if (b->oom) return;
    if (b->len == b->cap) {
        size_t ncap = b->cap ? (b->cap * 2u) : 256u;
        if (ncap < b->cap || ncap > (size_t)(1u << 24)) {
            b->oom = true;
            return;
        }
        uint32_t *nw = (uint32_t *)realloc(b->words, ncap * sizeof(uint32_t));
        if (!nw) {
            b->oom = true;
            return;
        }
        b->words = nw;
        b->cap = ncap;
    }
    b->words[b->len++] = w;
}

static void spv_wb_emit(SpvWordBuf *b, uint32_t op, const uint32_t *args, uint32_t nargs) {
    spv_wb_push(b, ((1u + nargs) << 16) | (op & 0xFFFFu));
    for (uint32_t i = 0u; i < nargs; ++i) spv_wb_push(b, args[i]);
}

static int spv_find_var(const SpvIfaceVar *vars, size_t n, uint32_t id) {
    for (size_t i = 0u; i < n; ++i) {
        if (vars[i].var_id == id) return (int)i;
    }
    return -1;
}

static bool spv_is_scalar32(const SpvScalarType *scalars, size_t n, uint32_t id) {
    for (size_t i = 0u; i < n; ++i) {
        if (scalars[i].id == id) return true;
    }
    return false;
}

static uint32_t spv_find_vec_type(const SpvVecType *vecs, size_t n, uint32_t elem, uint32_t cnt) {
    for (size_t i = 0u; i < n; ++i) {
        if (vecs[i].elem_type == elem && vecs[i].count == cnt) return vecs[i].id;
    }
    return 0u;
}

static uint32_t spv_find_ptr_type(const SpvPtrType *ptrs, size_t n, uint32_t pointee) {
    for (size_t i = 0u; i < n; ++i) {
        if (ptrs[i].pointee_type == pointee) return ptrs[i].id;
    }
    return 0u;
}

static size_t spv_entry_point_iface_offset(const uint32_t *args, uint32_t nargs) {
    if (nargs < 3u) return (size_t)nargs;
    size_t idx = 2u;
    while (idx < (size_t)nargs) {
        uint32_t w = args[idx++];
        if ((w & 0x000000FFu) == 0u || (w & 0x0000FF00u) == 0u ||
            (w & 0x00FF0000u) == 0u || (w & 0xFF000000u) == 0u) {
            return idx;
        }
    }
    return (size_t)nargs;
}

static bool spv_op_may_use_pointer_other_than_load_store(uint32_t op) {
    switch (op) {
    case SPV_OP_EXT_INST:
    case SPV_OP_FUNCTION_CALL:
    case SPV_OP_COPY_MEMORY:
    case SPV_OP_COPY_MEMORY_SIZED:
    case SPV_OP_ACCESS_CHAIN:
    case SPV_OP_IN_BOUNDS_ACCESS_CHAIN:
    case SPV_OP_PTR_ACCESS_CHAIN:
    case SPV_OP_ARRAY_LENGTH:
    case SPV_OP_IN_BOUNDS_PTR_AC:
    case SPV_OP_COPY_OBJECT:
    case SPV_OP_CONVERT_PTR_TO_U:
    case SPV_OP_GENERIC_CAST_TO_PTR:
    case SPV_OP_GENERIC_CAST_TO_PTR_EX:
    case SPV_OP_BITCAST:
    case SPV_OP_SELECT:
    case SPV_OP_PHI:
    case SPV_OP_PTR_EQUAL:
    case SPV_OP_PTR_NOT_EQUAL:
    case SPV_OP_PTR_DIFF:
        return true;
    default:
        return false;
    }
}

/* Rewrites a graphics SPIR-V module to merge split-component inter-stage
 * varying Locations (Output in VS/TES/GS, Input in FS).
 * Returns true and allocates *out_words (*out_word_count words) ONLY if at
 * least one Location was safely merged. Otherwise returns false and leaves
 * *out_words == NULL. */
static bool uml_vk_spirv_pack_split_varyings(
        const uint32_t *words,
        size_t word_count,
        size_t max_output_words,
        uint32_t **out_words,
        size_t *out_word_count) {
    *out_words = NULL;
    *out_word_count = 0u;
    if (!words || word_count < 5u || word_count > max_output_words) return false;
    if (words[0] != SPV_MAGIC_NUMBER) return false;
    uint32_t next_id = words[3];
    if (next_id == 0u || next_id > 0x00800000u) return false;

    /* Pass 0: structural validation, execution model classification, and counts */
    uint32_t target_sc = 0u;
    size_t entry_count = 0u;
    size_t first_func_pos = 0u;
    size_t n_scalars = 0u, n_vecs = 0u, n_ptrs = 0u, n_vars = 0u;

    for (size_t pos = 5u; pos < word_count; ) {
        uint32_t hdr = words[pos];
        uint32_t wc = hdr >> 16;
        uint32_t op = hdr & 0xFFFFu;
        if (wc == 0u || pos + wc > word_count) return false;
        const uint32_t *a = &words[pos + 1u];
        uint32_t na = wc - 1u;
        if (op == SPV_OP_FUNCTION && first_func_pos == 0u) first_func_pos = pos;
        if (op == SPV_OP_ENTRY_POINT) {
            if (na < 3u) return false;
            uint32_t sc = 0u;
            if (a[0] == SPV_EXEC_MODEL_FRAGMENT) {
                sc = SPV_STORAGE_CLASS_INPUT;
            } else if (a[0] == SPV_EXEC_MODEL_VERTEX ||
                       a[0] == SPV_EXEC_MODEL_TESS_EVAL ||
                       a[0] == SPV_EXEC_MODEL_GEOMETRY) {
                sc = SPV_STORAGE_CLASS_OUTPUT;
            } else {
                return false;
            }
            if (entry_count == 0u) target_sc = sc;
            else if (target_sc != sc) return false;
            entry_count++;
        } else if (op == SPV_OP_GROUP_DECORATE) {
            return false;
        } else if (op == SPV_OP_TYPE_FLOAT && na == 2u && a[1] == 32u) {
            n_scalars++;
        } else if (op == SPV_OP_TYPE_INT && na == 3u && a[1] == 32u) {
            n_scalars++;
        } else if (op == SPV_OP_TYPE_VECTOR && na == 3u && a[2] >= 2u && a[2] <= 4u) {
            n_vecs++;
        } else if (op == SPV_OP_TYPE_POINTER && na == 3u) {
            n_ptrs++;
        } else if (op == SPV_OP_VARIABLE && na >= 3u) {
            n_vars++;
        }
        pos += wc;
    }
    if (entry_count == 0u || target_sc == 0u || first_func_pos == 0u || n_vars == 0u || n_scalars == 0u) {
        return false;
    }

    SpvScalarType *scalars = (SpvScalarType *)calloc(n_scalars, sizeof(*scalars));
    SpvVecType *vecs = (SpvVecType *)calloc(n_vecs + n_vars + 1u, sizeof(*vecs));
    SpvPtrType *ptrs = (SpvPtrType *)calloc(n_ptrs + n_vars * 2u + 1u, sizeof(*ptrs));
    SpvIfaceVar *vars = (SpvIfaceVar *)calloc(n_vars, sizeof(*vars));
    SpvNewDecl *decls = (SpvNewDecl *)calloc(n_vars * 4u + 6u, sizeof(*decls));
    if (!scalars || !vecs || !ptrs || !vars || !decls) {
        free(scalars); free(vecs); free(ptrs); free(vars); free(decls);
        return false;
    }

    size_t sc_i = 0u, vc_i = 0u, pt_i = 0u, vr_i = 0u, dc_i = 0u;
    uint32_t u32_tid = 0u;
    uint32_t const_u32[4] = { 0u, 0u, 0u, 0u };

    /* Pass 1: collect types, uint32 constants 0..3, and target-storage-class variables */
    for (size_t pos = 5u; pos < first_func_pos; ) {
        uint32_t wc = words[pos] >> 16;
        uint32_t op = words[pos] & 0xFFFFu;
        const uint32_t *a = &words[pos + 1u];
        uint32_t na = wc - 1u;
        if (op == SPV_OP_TYPE_FLOAT && na == 2u && a[1] == 32u) {
            scalars[sc_i++] = (SpvScalarType){ a[0], op, 0u };
        } else if (op == SPV_OP_TYPE_INT && na == 3u && a[1] == 32u) {
            scalars[sc_i++] = (SpvScalarType){ a[0], op, a[2] };
            if (a[2] == 0u && u32_tid == 0u) u32_tid = a[0];
        } else if (op == SPV_OP_CONSTANT && na == 3u && u32_tid != 0u && a[0] == u32_tid && a[2] < 4u) {
            if (const_u32[a[2]] == 0u) const_u32[a[2]] = a[1];
        } else if (op == SPV_OP_TYPE_VECTOR && na == 3u && a[2] >= 2u && a[2] <= 4u) {
            vecs[vc_i++] = (SpvVecType){ a[0], a[1], a[2] };
        } else if (op == SPV_OP_TYPE_POINTER && na == 3u && a[1] == target_sc) {
            ptrs[pt_i++] = (SpvPtrType){ a[0], a[2] };
        } else if (op == SPV_OP_VARIABLE && na >= 3u && a[2] == target_sc) {
            vars[vr_i].var_id = a[1];
            vars[vr_i].ptr_type = a[0];
            if (na != 3u) vars[vr_i].ineligible = true;
            vr_i++;
        }
        pos += wc;
    }

    if (vr_i == 0u) {
        free(scalars); free(vecs); free(ptrs); free(vars); free(decls);
        return false;
    }

    /* Resolve pointee / scalar type / width for each variable */
    for (size_t i = 0u; i < vr_i; ++i) {
        uint32_t pointee = 0u;
        for (size_t p = 0u; p < pt_i; ++p) {
            if (ptrs[p].id == vars[i].ptr_type) { pointee = ptrs[p].pointee_type; break; }
        }
        vars[i].pointee_type = pointee;
        if (pointee == 0u) {
            vars[i].ineligible = true;
            continue;
        }
        if (spv_is_scalar32(scalars, sc_i, pointee)) {
            vars[i].scalar_type = pointee;
            vars[i].width = 1u;
        } else {
            bool matched = false;
            for (size_t v = 0u; v < vc_i; ++v) {
                if (vecs[v].id == pointee && vecs[v].count >= 2u && vecs[v].count <= 3u &&
                    spv_is_scalar32(scalars, sc_i, vecs[v].elem_type)) {
                    vars[i].scalar_type = vecs[v].elem_type;
                    vars[i].width = vecs[v].count;
                    matched = true;
                    break;
                }
            }
            if (!matched) vars[i].ineligible = true;
        }
    }

    /* Pass 2: collect decorations, entry point membership, and validate all function uses */
    for (size_t pos = 5u; pos < word_count; ) {
        uint32_t wc = words[pos] >> 16;
        uint32_t op = words[pos] & 0xFFFFu;
        const uint32_t *a = &words[pos + 1u];
        uint32_t na = wc - 1u;

        if (pos < first_func_pos) {
            if (op == SPV_OP_ENTRY_POINT) {
                size_t off = spv_entry_point_iface_offset(a, na);
                for (size_t k = off; k < (size_t)na; ++k) {
                    int vi = spv_find_var(vars, vr_i, a[k]);
                    if (vi >= 0) vars[vi].in_entry_interface = true;
                }
            } else if (op == SPV_OP_DECORATE && na >= 2u) {
                int vi = spv_find_var(vars, vr_i, a[0]);
                if (vi >= 0) {
                    uint32_t dec = a[1];
                    if (dec == SPV_DEC_LOCATION && na == 3u && !vars[vi].has_location) {
                        vars[vi].has_location = true;
                        vars[vi].location = a[2];
                    } else if (dec == SPV_DEC_COMPONENT && na == 3u && !vars[vi].has_component && a[2] < 4u) {
                        vars[vi].has_component = true;
                        vars[vi].component = a[2];
                    } else if (dec == SPV_DEC_FLAT && na == 2u) {
                        vars[vi].interp_mask |= (1u << 0);
                    } else if (dec == SPV_DEC_NOPERSPECTIVE && na == 2u) {
                        vars[vi].interp_mask |= (1u << 1);
                    } else if (dec == SPV_DEC_CENTROID && na == 2u) {
                        vars[vi].interp_mask |= (1u << 2);
                    } else if (dec == SPV_DEC_SAMPLE && na == 2u) {
                        vars[vi].interp_mask |= (1u << 3);
                    } else if (dec == SPV_DEC_PATCH && na == 2u) {
                        vars[vi].interp_mask |= (1u << 4);
                    } else if (dec == SPV_DEC_INVARIANT && na == 2u) {
                        vars[vi].interp_mask |= (1u << 5);
                    } else {
                        vars[vi].ineligible = true;
                    }
                }
            } else if ((op == SPV_OP_DECORATE_ID || op == SPV_OP_DECORATE_STRING) && na >= 1u) {
                int vi = spv_find_var(vars, vr_i, a[0]);
                if (vi >= 0) vars[vi].ineligible = true;
            }
        } else {
            if (op == SPV_OP_LOAD && na >= 3u) {
                int vi = spv_find_var(vars, vr_i, a[2]);
                if (vi >= 0 && a[0] != vars[vi].pointee_type) {
                    vars[vi].ineligible = true;
                }
                int v0 = spv_find_var(vars, vr_i, a[0]);
                int v1 = spv_find_var(vars, vr_i, a[1]);
                if (v0 >= 0) vars[v0].ineligible = true;
                if (v1 >= 0) vars[v1].ineligible = true;
            } else if (op == SPV_OP_STORE && na >= 2u) {
                int v0 = spv_find_var(vars, vr_i, a[0]);
                if (v0 >= 0 && target_sc != SPV_STORAGE_CLASS_OUTPUT) {
                    vars[v0].ineligible = true;
                }
                int v1 = spv_find_var(vars, vr_i, a[1]);
                if (v1 >= 0) vars[v1].ineligible = true;
            } else if (spv_op_may_use_pointer_other_than_load_store(op)) {
                uint32_t start = (op == SPV_OP_EXT_INST) ? 4u : 0u;
                for (uint32_t k = start; k < na; ++k) {
                    int vi = spv_find_var(vars, vr_i, a[k]);
                    if (vi >= 0) vars[vi].ineligible = true;
                }
            }
        }
        pos += wc;
    }

    /* Group by Location and decide which Locations can be safely packed */
    size_t merged_locations = 0u;
    bool need_u32_consts = false;
    for (size_t i = 0u; i < vr_i; ++i) {
        if (!vars[i].has_location || vars[i].merged) continue;
        uint32_t loc = vars[i].location;

        bool seen_earlier = false;
        for (size_t j = 0u; j < i; ++j) {
            if (vars[j].has_location && vars[j].location == loc) {
                seen_earlier = true;
                break;
            }
        }
        if (seen_earlier) continue;

        size_t grp_cnt = 0u;
        bool grp_ok = true;
        bool needs_pack = false;
        uint32_t scalar_type = vars[i].scalar_type;
        uint32_t interp_mask = vars[i].interp_mask;
        uint32_t used_mask = 0u;
        uint32_t max_w = 0u;
        int keeper_idx = -1;

        for (size_t j = i; j < vr_i; ++j) {
            if (!vars[j].has_location || vars[j].location != loc) continue;
            grp_cnt++;
            if (vars[j].ineligible || !vars[j].in_entry_interface ||
                vars[j].scalar_type == 0u ||
                vars[j].scalar_type != scalar_type ||
                vars[j].interp_mask != interp_mask) {
                grp_ok = false;
                break;
            }
            uint32_t c = vars[j].component;
            uint32_t w = vars[j].width;
            if (c + w > 4u) {
                grp_ok = false;
                break;
            }
            uint32_t bits = ((1u << w) - 1u) << c;
            if ((used_mask & bits) != 0u) {
                grp_ok = false;
                break;
            }
            used_mask |= bits;
            if (c + w > max_w) max_w = c + w;
            if (c > 0u) needs_pack = true;
            if (keeper_idx < 0 || vars[j].component < vars[keeper_idx].component) {
                keeper_idx = (int)j;
            }
        }
        if (grp_cnt >= 2u) needs_pack = true;
        if (!grp_ok || !needs_pack || max_w < 2u || max_w > 4u || keeper_idx < 0) continue;

        /* For Output storage class, emit uint32 type & constants 0..3 once before any uses. */
        if (target_sc == SPV_STORAGE_CLASS_OUTPUT && !need_u32_consts) {
            need_u32_consts = true;
            if (u32_tid == 0u) {
                u32_tid = next_id++;
                decls[dc_i++] = (SpvNewDecl){ SPV_OP_TYPE_INT, { u32_tid, 32u, 0u, 0u }, 3u };
            }
            for (uint32_t c = 0u; c < 4u; ++c) {
                if (const_u32[c] == 0u) {
                    const_u32[c] = next_id++;
                    decls[dc_i++] = (SpvNewDecl){ SPV_OP_CONSTANT, { u32_tid, const_u32[c], c, 0u }, 3u };
                }
            }
        }

        uint32_t vec_tid = spv_find_vec_type(vecs, vc_i, scalar_type, max_w);
        if (vec_tid == 0u) {
            vec_tid = next_id++;
            vecs[vc_i++] = (SpvVecType){ vec_tid, scalar_type, max_w };
            decls[dc_i++] = (SpvNewDecl){ SPV_OP_TYPE_VECTOR, { vec_tid, scalar_type, max_w, 0u }, 3u };
        }
        uint32_t ptr_tid = spv_find_ptr_type(ptrs, pt_i, vec_tid);
        if (ptr_tid == 0u) {
            ptr_tid = next_id++;
            ptrs[pt_i++] = (SpvPtrType){ ptr_tid, vec_tid };
            decls[dc_i++] = (SpvNewDecl){ SPV_OP_TYPE_POINTER, { ptr_tid, target_sc, vec_tid, 0u }, 3u };
        }
        uint32_t scalar_ptr_tid = 0u;
        if (target_sc == SPV_STORAGE_CLASS_OUTPUT) {
            scalar_ptr_tid = spv_find_ptr_type(ptrs, pt_i, scalar_type);
            if (scalar_ptr_tid == 0u) {
                scalar_ptr_tid = next_id++;
                ptrs[pt_i++] = (SpvPtrType){ scalar_ptr_tid, scalar_type };
                decls[dc_i++] = (SpvNewDecl){ SPV_OP_TYPE_POINTER, { scalar_ptr_tid, target_sc, scalar_type, 0u }, 3u };
            }
        }
        uint32_t keeper_id = vars[keeper_idx].var_id;
        decls[dc_i++] = (SpvNewDecl){ SPV_OP_VARIABLE, { ptr_tid, keeper_id, target_sc, 0u }, 3u };

        for (size_t j = i; j < vr_i; ++j) {
            if (!vars[j].has_location || vars[j].location != loc) continue;
            vars[j].merged = true;
            vars[j].is_keeper = ((int)j == keeper_idx);
            vars[j].keeper_id = keeper_id;
            vars[j].merged_vec_type = vec_tid;
            vars[j].merged_scalar_ptr_type = scalar_ptr_tid;
        }
        merged_locations++;
    }

    if (merged_locations == 0u) {
        free(scalars); free(vecs); free(ptrs); free(vars); free(decls);
        return false;
    }

    /* Pass 3: emit rewritten SPIR-V module */
    SpvWordBuf out = { 0 };
    out.cap = word_count + dc_i * 4u + 128u;
    out.words = (uint32_t *)malloc(out.cap * sizeof(uint32_t));
    if (!out.words) {
        free(scalars); free(vecs); free(ptrs); free(vars); free(decls);
        return false;
    }
    for (size_t i = 0u; i < 5u; ++i) spv_wb_push(&out, words[i]);

    bool emitted_decls = false;
    for (size_t pos = 5u; pos < word_count && !out.oom; ) {
        uint32_t wc = words[pos] >> 16;
        uint32_t op = words[pos] & 0xFFFFu;
        const uint32_t *a = &words[pos + 1u];
        uint32_t na = wc - 1u;

        if (pos == first_func_pos && !emitted_decls) {
            emitted_decls = true;
            for (size_t d = 0u; d < dc_i; ++d) {
                spv_wb_emit(&out, decls[d].op, decls[d].a, decls[d].nargs);
            }
        }

        if (op == SPV_OP_ENTRY_POINT) {
            size_t off = spv_entry_point_iface_offset(a, na);
            uint32_t kept_iface = 0u;
            for (size_t k = off; k < (size_t)na; ++k) {
                int vi = spv_find_var(vars, vr_i, a[k]);
                if (vi < 0 || !vars[vi].merged || vars[vi].is_keeper) kept_iface++;
            }
            spv_wb_push(&out, ((1u + (uint32_t)off + kept_iface) << 16) | op);
            for (size_t k = 0u; k < off; ++k) spv_wb_push(&out, a[k]);
            for (size_t k = off; k < (size_t)na; ++k) {
                int vi = spv_find_var(vars, vr_i, a[k]);
                if (vi < 0 || !vars[vi].merged || vars[vi].is_keeper) spv_wb_push(&out, a[k]);
            }
            pos += wc;
            continue;
        }

        if (op == SPV_OP_NAME && na >= 1u) {
            int vi = spv_find_var(vars, vr_i, a[0]);
            if (vi >= 0 && vars[vi].merged && !vars[vi].is_keeper) {
                pos += wc;
                continue;
            }
        }

        if (op == SPV_OP_DECORATE && na >= 2u) {
            int vi = spv_find_var(vars, vr_i, a[0]);
            if (vi >= 0 && vars[vi].merged) {
                if (!vars[vi].is_keeper || a[1] == SPV_DEC_COMPONENT) {
                    pos += wc;
                    continue;
                }
            }
        }

        if (op == SPV_OP_VARIABLE && na >= 3u && a[2] == target_sc) {
            int vi = spv_find_var(vars, vr_i, a[1]);
            if (vi >= 0 && vars[vi].merged) {
                pos += wc;
                continue;
            }
        }

        if (op == SPV_OP_LOAD && na >= 3u) {
            int vi = spv_find_var(vars, vr_i, a[2]);
            if (vi >= 0 && vars[vi].merged) {
                uint32_t tmp_id = next_id++;
                spv_wb_push(&out, ((1u + na) << 16) | SPV_OP_LOAD);
                spv_wb_push(&out, vars[vi].merged_vec_type);
                spv_wb_push(&out, tmp_id);
                spv_wb_push(&out, vars[vi].keeper_id);
                for (uint32_t k = 3u; k < na; ++k) spv_wb_push(&out, a[k]);

                if (vars[vi].width == 1u) {
                    uint32_t ex[4] = { a[0], a[1], tmp_id, vars[vi].component };
                    spv_wb_emit(&out, SPV_OP_COMPOSITE_EXTRACT, ex, 4u);
                } else {
                    uint32_t sh[7] = { a[0], a[1], tmp_id, tmp_id, 0u, 0u, 0u };
                    for (uint32_t c = 0u; c < vars[vi].width; ++c) {
                        sh[4u + c] = vars[vi].component + c;
                    }
                    spv_wb_emit(&out, SPV_OP_VECTOR_SHUFFLE, sh, 4u + vars[vi].width);
                }
                pos += wc;
                continue;
            }
        }

        if (op == SPV_OP_STORE && na >= 2u && target_sc == SPV_STORAGE_CLASS_OUTPUT) {
            int vi = spv_find_var(vars, vr_i, a[0]);
            if (vi >= 0 && vars[vi].merged) {
                if (vars[vi].width == 1u) {
                    uint32_t ptr_id = next_id++;
                    uint32_t ac[4] = {
                        vars[vi].merged_scalar_ptr_type,
                        ptr_id,
                        vars[vi].keeper_id,
                        const_u32[vars[vi].component],
                    };
                    spv_wb_emit(&out, SPV_OP_ACCESS_CHAIN, ac, 4u);
                    spv_wb_push(&out, ((1u + na) << 16) | SPV_OP_STORE);
                    spv_wb_push(&out, ptr_id);
                    spv_wb_push(&out, a[1]);
                    for (uint32_t k = 2u; k < na; ++k) spv_wb_push(&out, a[k]);
                } else {
                    for (uint32_t c = 0u; c < vars[vi].width; ++c) {
                        uint32_t elem_id = next_id++;
                        uint32_t ex[4] = { vars[vi].scalar_type, elem_id, a[1], c };
                        spv_wb_emit(&out, SPV_OP_COMPOSITE_EXTRACT, ex, 4u);

                        uint32_t ptr_id = next_id++;
                        uint32_t ac[4] = {
                            vars[vi].merged_scalar_ptr_type,
                            ptr_id,
                            vars[vi].keeper_id,
                            const_u32[vars[vi].component + c],
                        };
                        spv_wb_emit(&out, SPV_OP_ACCESS_CHAIN, ac, 4u);

                        spv_wb_push(&out, ((1u + na) << 16) | SPV_OP_STORE);
                        spv_wb_push(&out, ptr_id);
                        spv_wb_push(&out, elem_id);
                        for (uint32_t k = 2u; k < na; ++k) spv_wb_push(&out, a[k]);
                    }
                }
                pos += wc;
                continue;
            }
        }

        for (uint32_t k = 0u; k < wc; ++k) spv_wb_push(&out, words[pos + k]);
        pos += wc;
    }

    free(scalars); free(vecs); free(ptrs); free(vars); free(decls);

    if (out.oom || out.len > max_output_words || next_id > 0x00FFFFFFu) {
        free(out.words);
        return false;
    }
    out.words[3] = next_id;
    *out_words = out.words;
    *out_word_count = out.len;
    return true;
}

/* Vendor/env gate for the narrow OpBitcast(+0.0f -> uint) normalization pass.
 * Enabled only on Qualcomm Adreno (vendorID 0x5143) unless disabled via
 * ORCHESTELLA_VK_DISABLE_SPIRV_BITCAST_ZERO=1 for diagnostic A/B testing. */
static bool uml_vk_spirv_bitcast_zero_enabled(uint32_t vendor_id) {
    const char *env = getenv("ORCHESTELLA_VK_DISABLE_SPIRV_BITCAST_ZERO");
    bool disabled = (env && strcmp(env, "1") == 0);
    return (!disabled && vendor_id == 0x5143u);
}

typedef struct {
    uint32_t id;
    uint32_t zero_const_id;
    size_t   decl_end_pos;
    bool     used;
    bool     emit_zero_const;
} SpvU32TypeEntry;

static int spv_find_u32_type(const SpvU32TypeEntry *arr, size_t n, uint32_t id) {
    for (size_t i = 0u; i < n; ++i) {
        if (arr[i].id == id) return (int)i;
    }
    return -1;
}

static bool spv_contains_id(const uint32_t *arr, size_t n, uint32_t id) {
    for (size_t i = 0u; i < n; ++i) {
        if (arr[i] == id) return true;
    }
    return false;
}

/* Narrow SPIR-V normalization pass for Qualcomm Adreno Vulkan 1.1 drivers:
 *
 * When a Uniform block contains an ArrayStride-4 uint[] wrapped inside a
 * 1-element struct array and the outer index is produced by
 *   OpBitcast %uint %float_pos0   (where %float_pos0 is OpConstant %float +0.0f)
 * Adreno miscomputes the element offset using std140 stride-16 instead of 4.
 *
 * Rewrites ONLY 4-word OpBitcast %uint %float_pos0 where %uint is OpTypeInt 32 0
 * and %float_pos0 is an OpConstant of OpTypeFloat 32 with exact IEEE-754 bit
 * pattern 0x00000000u (-0.0f 0x80000000u, non-zero constants, OpSpecConstant,
 * and dynamic operands are strictly excluded) in-place to:
 *   OpCopyObject %uint %uint_0
 * If the module lacks OpConstant %uint 0, emits it immediately after the
 * matching OpTypeInt 32 0 declaration (section 9) and updates the ID bound.
 * Returns true and allocates *out_words ONLY if at least one site was rewritten. */
static bool uml_vk_spirv_normalize_bitcast_pos_zero(
        const uint32_t *words,
        size_t word_count,
        size_t max_output_words,
        uint32_t **out_words,
        size_t *out_word_count,
        size_t *out_hit_count) {
    *out_words = NULL;
    *out_word_count = 0u;
    if (out_hit_count) *out_hit_count = 0u;
    if (!words || word_count < 5u || word_count > max_output_words) return false;
    if (words[0] != SPV_MAGIC_NUMBER) return false;
    uint32_t next_id = words[3];
    if (next_id == 0u || next_id > 0x00800000u) return false;

    size_t first_func_pos = 0u;
    size_t n_u32 = 0u, n_f32 = 0u, n_const = 0u;
    for (size_t pos = 5u; pos < word_count; ) {
        uint32_t hdr = words[pos];
        uint32_t wc = hdr >> 16;
        uint32_t op = hdr & 0xFFFFu;
        if (wc == 0u || pos + wc > word_count) return false;
        const uint32_t *a = &words[pos + 1u];
        uint32_t na = wc - 1u;
        if (op == SPV_OP_FUNCTION && first_func_pos == 0u) first_func_pos = pos;
        if (first_func_pos == 0u) {
            if (op == SPV_OP_TYPE_INT && na == 3u && a[1] == 32u && a[2] == 0u) {
                n_u32++;
            } else if (op == SPV_OP_TYPE_FLOAT && na == 2u && a[1] == 32u) {
                n_f32++;
            } else if (op == SPV_OP_CONSTANT && na == 3u) {
                n_const++;
            }
        }
        pos += wc;
    }
    if (first_func_pos == 0u || n_u32 == 0u || n_f32 == 0u || n_const == 0u) {
        return false;
    }

    SpvU32TypeEntry *u32_types = (SpvU32TypeEntry *)calloc(n_u32, sizeof(*u32_types));
    uint32_t *f32_types = (uint32_t *)calloc(n_f32, sizeof(*f32_types));
    uint32_t *f32_pos0_ids = (uint32_t *)calloc(n_const, sizeof(*f32_pos0_ids));
    if (!u32_types || !f32_types || !f32_pos0_ids) {
        free(u32_types); free(f32_types); free(f32_pos0_ids);
        return false;
    }

    size_t u32_i = 0u, f32_i = 0u, pos0_i = 0u;
    for (size_t pos = 5u; pos < first_func_pos; ) {
        uint32_t wc = words[pos] >> 16;
        uint32_t op = words[pos] & 0xFFFFu;
        const uint32_t *a = &words[pos + 1u];
        uint32_t na = wc - 1u;
        if (op == SPV_OP_TYPE_INT && na == 3u && a[1] == 32u && a[2] == 0u) {
            u32_types[u32_i++] = (SpvU32TypeEntry){
                .id = a[0],
                .zero_const_id = 0u,
                .decl_end_pos = pos + wc,
                .used = false,
                .emit_zero_const = false,
            };
        } else if (op == SPV_OP_TYPE_FLOAT && na == 2u && a[1] == 32u) {
            f32_types[f32_i++] = a[0];
        } else if (op == SPV_OP_CONSTANT && na == 3u) {
            if (a[2] == 0x00000000u && spv_contains_id(f32_types, f32_i, a[0])) {
                f32_pos0_ids[pos0_i++] = a[1];
            } else if (a[2] == 0u) {
                int ut = spv_find_u32_type(u32_types, u32_i, a[0]);
                if (ut >= 0 && u32_types[ut].zero_const_id == 0u) {
                    u32_types[ut].zero_const_id = a[1];
                }
            }
        }
        pos += wc;
    }

    if (pos0_i == 0u) {
        free(u32_types); free(f32_types); free(f32_pos0_ids);
        return false;
    }

    size_t hits = 0u;
    for (size_t pos = first_func_pos; pos < word_count; ) {
        uint32_t wc = words[pos] >> 16;
        uint32_t op = words[pos] & 0xFFFFu;
        const uint32_t *a = &words[pos + 1u];
        if (op == SPV_OP_BITCAST && wc == 4u && spv_contains_id(f32_pos0_ids, pos0_i, a[2])) {
            int ut = spv_find_u32_type(u32_types, u32_i, a[0]);
            if (ut >= 0) {
                u32_types[ut].used = true;
                hits++;
            }
        }
        pos += wc;
    }

    if (hits == 0u) {
        free(u32_types); free(f32_types); free(f32_pos0_ids);
        return false;
    }

    size_t added_consts = 0u;
    for (size_t i = 0u; i < u32_i; ++i) {
        if (u32_types[i].used && u32_types[i].zero_const_id == 0u) {
            if (next_id >= 0x00FFFFFFu) {
                free(u32_types); free(f32_types); free(f32_pos0_ids);
                return false;
            }
            u32_types[i].zero_const_id = next_id++;
            u32_types[i].emit_zero_const = true;
            added_consts++;
        }
    }

    if (added_consts > (max_output_words - word_count) / 4u) {
        free(u32_types); free(f32_types); free(f32_pos0_ids);
        return false;
    }

    size_t out_len = word_count + added_consts * 4u;
    uint32_t *out = (uint32_t *)malloc(out_len * sizeof(uint32_t));
    if (!out) {
        free(u32_types); free(f32_types); free(f32_pos0_ids);
        return false;
    }

    size_t dst = 0u;
    for (size_t i = 0u; i < 5u; ++i) out[dst++] = words[i];

    for (size_t pos = 5u; pos < word_count; ) {
        uint32_t wc = words[pos] >> 16;
        uint32_t op = words[pos] & 0xFFFFu;
        const uint32_t *a = &words[pos + 1u];

        if (pos >= first_func_pos && op == SPV_OP_BITCAST && wc == 4u &&
            spv_contains_id(f32_pos0_ids, pos0_i, a[2])) {
            int ut = spv_find_u32_type(u32_types, u32_i, a[0]);
            if (ut >= 0) {
                out[dst++] = (4u << 16) | SPV_OP_COPY_OBJECT;
                out[dst++] = a[0];
                out[dst++] = a[1];
                out[dst++] = u32_types[ut].zero_const_id;
                pos += wc;
                continue;
            }
        }

        for (uint32_t k = 0u; k < wc; ++k) out[dst++] = words[pos + k];
        size_t end_pos = pos + wc;
        if (added_consts > 0u && pos < first_func_pos && op == SPV_OP_TYPE_INT && wc == 4u) {
            for (size_t i = 0u; i < u32_i; ++i) {
                if (u32_types[i].emit_zero_const && u32_types[i].decl_end_pos == end_pos) {
                    out[dst++] = (4u << 16) | SPV_OP_CONSTANT;
                    out[dst++] = u32_types[i].id;
                    out[dst++] = u32_types[i].zero_const_id;
                    out[dst++] = 0u;
                    break;
                }
            }
        }
        pos = end_pos;
    }

    free(u32_types); free(f32_types); free(f32_pos0_ids);

    if (dst != out_len) {
        free(out);
        return false;
    }
    out[3] = next_id;
    *out_words = out;
    *out_word_count = out_len;
    if (out_hit_count) *out_hit_count = hits;
    return true;
}

#endif /* UML_VK_SPIRV_INC */
