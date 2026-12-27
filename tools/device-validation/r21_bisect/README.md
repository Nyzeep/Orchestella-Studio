# R21 蓝块二分着色器探针

用于隔离 R21 报告中 `RGBA32F` 无混合离屏重放全 `R=G=A=0, B>=1` 的根因层级：转发序列化/内存布局 vs 宿主机 Adreno 驱动编译器/指令行为。

## 二分阶梯（同一份 `.spv` 字节同时跑宿主原生与来宾转发）

| 用例 | 隔离变量 | 预期 (RGBA32F) | `std140` 步幅 16 错位特征 |
| --- | --- | --- | --- |
| `s0_const` | 管线、附件与读回 | `(0.125, 0.25, 0.5, 0.75)` | — |
| `s1_interp` | 顶点插值与 varying | `(u, v, 1-u, 1)` | — |
| `s2a_ubo_std140_vec4` | 基础 UBO 与描述符集 (`std140 vec4[10]`) | `(1, 2, 3, 4)` | — |
| `s2b_ubo_scalar_u32_static` | `ArrayStride 4` `uint[40]` + `struct[1]` | `(3, 4, 5, 6)` | **`(9, 13, 17, 21)`** |
| `s2c_ubo_scalar_u32_bitcast_idx` | 追加 `OpBitcast %uint %float_0` 外层索引 | `(3, 4, 5, 6)` | **`(9, 13, 17, 21)`** |
| `s2d_ubo_scalar_u32_dynamic` | 动态 `ArrayStride 4` 索引 | 左 `(3..6)` 右 `(7..10)` | 左 `(9,13,17,21)` 右 `(25,29,33,37)` |
| `s2e_ubo_scalar_u32_nostructarr` | 去掉 `struct[1]` 包装 | `(3, 4, 5, 6)` | **`(9, 13, 17, 21)`** |
| `s2f_ubo_scalar_f32_static` | `ArrayStride 4` `float[40]`（无 `OpBitcast`） | `(3, 4, 5, 6)` | **`(9, 13, 17, 21)`** |
| `s2g_ubo_std140_uvec4_packed` | `std140 uvec4[10]` 解包（候选修复） | `(3, 4, 5, 6)` | — |
| `s2h_ubo_scalar_u32_niri_const` | 注入 Niri 实测常量（`shadow_color`/`geo_size`） | `(0, 0, 0, 0.313726)` | **`(0, 0, 1292, 0)`** |
| `s2i_ubo_scalar_u32_pushdesc` | `vkCmdPushDescriptorSetKHR` 对照 | `(3, 4, 5, 6)` | **`(9, 13, 17, 21)`** |
| `s3a_math_const` | 纯 ALU（`erf`/`Exp2`/`Sqrt`/`select`，无 UBO） | CPU 参考值 | — |
| `s3b_math_std140_uvec4` | 完整阴影算术 + `std140 uvec4[10]` | CPU 参考值 | — |

可选参数 `--niri-spv-dir` 可把本机归档的原始 Niri SPIR-V 一并校验并复制进输出目录供对照，不会把归档二进制提交进仓库。

## 归因矩阵

- **宿主原生通过、来宾转发失败**：根因在转发协议/序列化/`pNext` 或内存同步。
- **宿主原生与来宾转发在 `s2b/s2c/s2h` 同时命中 `fail_stride16`，而 `s2g`/`s3b` 通过**：根因在 Adreno Vulkan 1.1.128 驱动编译器忽略 `Uniform` 块数组的 `ArrayStride 4`（按 `std140` 步幅 16 寻址）。
- **`s2*` 全通过而 `s3a` 失败**：根因在 Adreno ALU/数学指令或分支编译。

## 离线构建与测试

```sh
python3 -B tools/device-validation/r21_bisect/bisect_shaders.py --out-dir build/r21-bisect-spv
sh tools/device-validation/r21_bisect/build.sh build/r21-bisect all
python3 -B -m unittest discover -s tools/device-validation/r21_bisect -p 'test_r21_bisect.py'
```
