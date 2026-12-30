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

## 概览阴影的原尺寸回放

原有 64×64 浮点探针只覆盖单笔无混合绘制。可选的 12544 字节片元模块与 R21 的 12068 字节模块不同。完整回放需要同次隔离采集的顶点、片元、四组 UBO 和顶点数据。核对原件和转写件的 SHA-256、指令差异、绘制顺序及绑定记录，禁止用历史探针替代。原始采集文件保存在仓外。

`draws.bin` 由下、右、左、上四笔依次拼接，每笔共 268 字节，全部小端，无填充。每笔依次是绑定 0 的 72 字节顶点 UBO、绑定 4 的 148 字节片元 UBO、顶点绑定 0 的四个 vec2 角点（32 字节）、实例绑定 1 的一个 vec4 矩形（16 字节）。回放使用 1278×692 BGRA8、负高度视口、三角带和预乘混合，保留四笔之间的顺序。目标是灰色背景上的阴影，完整桌面还包含其他图元，应另行验收。

```sh
cc -std=c11 -O2 -Wall -Wextra -Werror shadow_replay.c -lvulkan -o shadow_replay
export VK_DRIVER_FILES=/usr/share/vulkan/icd.d/lvp_icd.json
for mask in 1 2 4 8 15; do
    ./shadow_replay vertex.spv fragment.spv draws.bin "$mask" "$mask.bgra"
done
```

Android 端改用 NDK 的 AArch64 API 30 编译器，链接平台 Vulkan 库。仅在独占隔离会话运行，逐个核验输入摘要。掩码 1、2、4、8 各选一笔，15 选四笔。输出是紧密排列的 BGRA 原始像素，每份 3537504 字节，须逐字节与同掩码参考比较。最后一个可选参数 `stride`、`topology` 或 `both` 分别启用动态步幅、动态拓扑或两者。默认静态。扩展不可用时请求动态模式直接失败。静态回放一致不能单独证明动态状态的具体故障点。

针对 R21 完整实图，执行 `python3 -B ../r21_oracle.py overview.png --reference software-overview.png`。两张 1280×720 未缩放 PNG 必须保留同一客户区和阴影。先检查全客户区色度及底边梯度，再逐像素比较 884376 个客户区像素。输出包含有符号灰阶差、峰值和完整 16×4 差异块计数。像素有差异时退出非零。完整初始、概览和恢复三张外层帧仍要另行对照。

正式检查固定使用仓外 llvmpipe 参考，先核原始 PNG 摘要，再核解码后的 RGB 客户区摘要。只要参考不符就拒绝，包括把同一张错误图作为两端的情况。单纯查看两份任意样本的差距时另加 `--compare-only`，此模式只提供差异指标，没有验收结论。

只有在 `--isolated-diagnostics` 和 `ORCHESTELLA_VK_LEGACY_ZINK=1` 同时启用时，宿主才对实测的 Adreno 730 Vulkan 1.1.128 驱动版本隐藏 `VK_EXT_extended_dynamic_state` 及相关特性，让 Zink 创建静态管线。设 `ORCHESTELLA_VK_LEGACY_ALLOW_DYNAMIC_STATE=1` 可恢复原协商行为。此开关独立于 SPIR-V 零值规范化。对照时保持二进制、七笔绘制、颜色存取边界及其他开关相同。

## R21 精度与指针分离

两端均在独立目录生成以下十个输出。阴影沿用同一份四笔输入、实际顶点与转写片元。指针使用同批纹理片元和同一顶点，保留捕获的角点，按 24×24、原点 (637,399)、不透明度 1 重建矩阵。该矩阵是受控试验参数。外部指针来自 Debian Adwaita 48.1 的 default Xcursor，提取 24 px 预乘 BGRA，2304 字节。输入摘要由工具核验，不分发指针或原始模块。

```sh
./shadow_replay vertex.spv shadow.spv draws.bin 15 "$OUT/static"
for mode in source8 source32 packed10; do
    ./shadow_replay vertex.spv shadow.spv draws.bin 15 "$OUT/$mode" static "$mode"
done
for mode in linear nearest linear8 nearest8 linear10 nearest10; do
    ./shadow_replay vertex.spv cursor.spv draws.bin 1 "$OUT/$mode" static "$mode" pointer.bgra
done
python3 -B ../r21_precision.py --software "$REF" --actual "$VERIFY" --cpu "$CPU" --device "$GPU" --cursor pointer.bgra
```

`source8` 和 `source32` 关闭预乘混合，以 BGRA8 和 RGBA32F 读取黑色阴影的源 alpha。8 位混合用 38 级背景，10 位附件以 0.15 清屏。指针的 `linear` 和 `nearest` 只改变采样器，后缀 8 表示读取未混合纹素，后缀 10 表示改用 A2R10G10B10 和 0.25 背景。两路 10 位读回均取 RGB 高 8 位，不允许对结果择优取整。

工具逐点对照四条带、指针、初始与恢复帧，把量化模型预测值、独立硬件试验和完整 Niri 的验收分开。对照模型按 10 位目的色归一化，在浮点预乘混合后向下取高位。模型吻合不证明历史软件运行时的所有 EGL 状态。任何模拟或局部回放都不能拼回概览图替代原始证据。最终退出码只取决于原始两张概览图的严格判据。

## 输出指针分层对照

每个着色器变体使用独立空目录。记录所有输入摘要，按实际启用的 Vulkan 1.1 和标量块布局验证模块。以原始指针片元作对照，另测改变采样精度的单一变体，保留未改动的原始桌面截图。

```sh
for mode in scene8 scene32nearest scene32base; do
    ./shadow_replay vertex.spv shadow.spv draws.bin 15 "$OUT/$mode" static "$mode" pointer.bgra cursor.spv
done
python3 -B ../r21_scene.py --software "$REF" --actual "$VERIFY" --directory "$OUT" --cursor pointer.bgra
```

前两组将内外指针画到同一目标。工具另用半精度和单精度归一化模型预测两处 32F 值，逐位比对原始读回。第三组独立渲染全幅 32F 底图和内指针，全图统一投影后，在 (96,72) 对固定纹理做一次 8 位预乘合成。合成仅读取本次底图和指针源，不从参考图或其他回放取色。位置来自已知测试场景。该组仅检验分层假说，无法替代任意透明度、动态状态或真实桌面的完整验证。
