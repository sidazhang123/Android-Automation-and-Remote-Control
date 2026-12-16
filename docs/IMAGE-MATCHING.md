# 屏幕文字和图标匹配

在 2026-12-14 的 Redmi Note 10 真机测试中，轮廓匹配在 2,880 组文字与图标对照中全部判对，中位耗时 4.40 毫秒。另测 2,400 组小号金额，**2,160 次单数字替换都被拒绝，240 次同内容中漏了 2 次**。两次都发生在 JPEG 质量 55 叠加字号放大 4% 的条件下。下文给出样本构造、耗时口径和适用范围。

## 在自动化模块中选择接口

| 目标 | [ImageInspector](../android/app/src/main/java/dev/lowlatency/remote/device/ImageInspector.java) 调用 | 返回值 |
| --- | --- | --- |
| 查找位置，像素尺寸固定，要求颜色或透明通配 | `findTemplate(frame, template, region, tolerance)` | 首个命中的 Rect 或 null |
| 提取透明文字或图标的有效像素 | `prepareMaskedTemplate(template)` | 可跨帧复用的 MaskedTemplate |
| 查找同尺寸目标，允许部分像素有色差 | `findMaskedTemplate(frame, pattern, region, maxError)` | 误差最小的 Match 或 null |
| 查找多处同尺寸目标 | `findAllMaskedTemplates(frame, pattern, region, maxError, limit)` | 去重后至多 limit 个 Match，未命中返回空列表 |
| 已知一个字段或图标的大致区域，允许字号、缩放或压缩变化 | `matchesSimilar(frame, template, region)` | 整个区域内容是否相符 |
| 等待这个字段呈现目标内容 | `waitForSimilar(template, region, timeoutMs)` | 匹配后返回，超时抛 TimeoutException，取消向外传播 |

轮廓匹配要求模板和目标均为不透明位图，适合有明显笔画、背景较均匀的文字、表格行和扁平图标。深浅底均可。允许四周留白不同，区域须覆盖完整目标，并避开旁边的其他字段。`null` 代表整张位图。位置不固定时，可用精确方法先定位稳定图标，再相对图标划出要检查的字段。需要在全屏中搜索多个不同尺度的候选时，此布尔接口不能提供位置。

示例中的模板由模块放在 `res/raw/amount.png`。矩形用当前截图像素表示，右边和下边不包含在内。模板和外部传入的截图由调用方回收。

```java
// 已知单个金额字段的范围，等待最多三秒。等待期间复用模板特征并回收各帧。
Rect field = new Rect(88, 155, 1058, 285);
Bitmap expected = ctx.template(R.raw.amount);
try {
    ctx.vision().waitForSimilar(expected, field, 3000);
} finally {
    expected.recycle();
}
```

同一帧要核对多个字段时，可自行取一次 `ctx.screen().capture()`，对每个字段调用 `ctx.vision().matchesSimilar(frame, expected, field)`，最后回收这帧。图检在本机执行，不主动提交图片。

## 用透明模板定位重复目标

将文字或图标以原始尺寸保存为带透明通道的 PNG。保留需要比较的笔画和轮廓，把可能变化的背景设为全透明。完整模板含透明边距，须能放进搜索区域。模板位图预处理后即可回收。

```java
// 只比较指定列。匹配结果使用整帧坐标，可直接与同帧其他区域核对。
Bitmap label = ctx.template(R.raw.label);
MaskedTemplate pattern;
try {
    pattern = ctx.vision().prepareMaskedTemplate(label);
} finally {
    label.recycle();
}
Bitmap frame = ctx.screen().capture();
try {
    Rect column = new Rect(700, 450, 960, 1800);
    List<MaskedTemplate.Match> hits =
        ctx.vision().findAllMaskedTemplates(frame, pattern, column, 16, 12);
    for (MaskedTemplate.Match hit : hits) {
        ctx.report("匹配位置 (" + hit.x + ", " + hit.y + ")，误差 " + hit.error);
    }
} finally {
    frame.recycle();
}
```

[MaskedTemplate](../android/app/src/main/java/dev/lowlatency/remote/device/MaskedTemplate.java) 采用与 [OpenCV 掩膜平方差](https://docs.opencv.org/4.x/de/da9/tutorial_template_matching.html) 类似的逐位置比较方式。这里直接以模板 alpha 作为每个像素的权重，分数为 `sqrt(Σ alpha × (ΔR² + ΔG² + ΔB²) / (3 × Σ alpha))`。透明像素不参与计算，全透明模板无效。累计误差已超出允许上限时提前结束当前位置的比较。

- `maxError` 为 0 至 255 之间的均方根误差上限，越小越严格。示例中的 16 需要用同设备上的正反样本校准。即使单个像素色差较大，只要整体分数达标，也可能命中。
- `x, y` 是模板左上角，`width, height` 包含透明边距。结果按误差、纵坐标、横坐标升序排列。每选出一个目标，横纵距离均不超过模板半宽和半高的其他候选会被排除。需要从上到下处理时，请按纵坐标选择并在页面变化后重新取帧。
- 对相似短词或纯色区域，应限制搜索位置并额外核对页面。单个最低误差无法保证目标唯一。这里不做缩放或 OCR，其他尺度需重新准备模板。
- 多模板共用一帧原始 ARGB 数组时，可直接使用 `MaskedTemplate.prepare(argb, width, height)` 和 `pattern.findAll(frame, width, height, left, top, right, bottom, maxError, limit)`。坐标右、下界不包含在内。数组使用未预乘 RGB，搜索期间请保持输入只读。纯数组接口只检查线程中断，使用执行上下文时优先通过图检入口同时检查授权。

## 轮廓匹配的方法和来源

- 调研了 [Airtest 多尺度搜索](https://airtest.readthedocs.io/en/latest/_modules/airtest/aircv/multiscale_template_matching.html)。这里给定单个目标区域，直接按行和局部字块的前景范围换算尺度，避免为每个缩放比例都生成整张位图。字号变化可能让字符重新排布，因此分割只选双方均存在的投影空隙。
- 参考 [Leptonica 字符分类器的窗口 Hausdorff 检验](https://github.com/DanBloomberg/leptonica/blob/master/src/jbclass.c)，把每个字块的强笔画像素中心映射到另一张图，在局部 3 × 3 邻域寻找笔画支持，再交换方向检查。这样增笔、少笔都能单独否决匹配。结合相对行高、行宽及笔画的横向分布，降低拉伸后 `0` 和 `O` 重合的风险。
- 极小字符可能只有一像素间隙。参考 [Tesseract 字符归一化](https://tesseract-ocr.github.io/docs/das_tutorial2016/3CharacterClassifiers.pdf#page=24) 和 [OpenCV 归一化互相关](https://docs.opencv.org/4.x/df/dfb/group__imgproc__object.html)，等尺寸的小字直接检查灰度，尺寸变化时以笔画重心对齐，再把灰度分摊到 8 × 8 网格。相关性阈值 0.915 用开发样本校准。
- [SimilarPattern.java](../android/app/src/main/java/dev/lowlatency/remote/device/SimilarPattern.java) 用 Java 实现上述检查，没有打包识别库或 OCR 模型。它按轮廓判断相似性，无法输出文本。纯色、过低对比度或没有足够清晰笔画的区域可能直接返回 false。照片、渐变、跨字体、旋转和大幅换行未经验证。需要识别细微颜色、笔画粗细或透明通配时沿用精确接口。金额等关键操作建议再核实业务状态。

## 对照条件

Redmi Note 10（M2103K19C），Android 13，MIUI 14。使用 `dev.lowlatency.rclab` 独立测试构建，以手机 ART 的 app_process 直接加载临时 APK。使用 [HardwareRenderer 与 ImageReader](../android/tests/phone/HardwareMatchingLab.java) 在手机上绘制和读回自有离屏页面，以帧序色标验证数据。运行前后原安装均为 `dev.lowlatency.remote` 0.3.16，APK 摘要相同。测试未安装新包，未读取其他应用窗口。这里的数值衡量图检调用，真实 Root 采屏及浮层干扰另见[原镜像实测](REDMI-AUTOMATION.md)。

[测试页内容](../android/tests/phone/VisionLab.java) 包含未/末、日/目、己/已、口/囗、数字、拉丁字母、标点、多行文案、表格及图标。测 12 页，每页 12 行，每种条件各有同内容和单处改动两个标签，按渲染指令预定。前 8 页用于开发，后 4 页更换部分内容，沿用同一排版。后 4 页的 960 组中轮廓匹配全部正确。样本跨条件复用了文字和模板，不能由此推断其他字体或应用的准确率。

[配对计时](../android/tests/phone/MatchingLab.java) 使用相同的模板与 970 × 130 目标区域，原模板为 860 × 100。精确查找使用 RGB 各通道容差 12，按是否找到判断。轮廓匹配直接检查区域。两者交替先运行，手机单调时钟计时，包含调用内检查、Bitmap 像素提取、模板处理和匹配，不含渲染、取帧、模板裁剪、JPEG 编解码和写盘。P50 为中位数，P95 取最近秩。表内耗时单位为毫秒。

| 条件，每行 288 组 | 精确准确率 | 轮廓准确率 | 精确 P50 / P95 | 轮廓 P50 / P95 |
| --- | ---: | ---: | ---: | ---: |
| 原尺寸无损 | 100% | 100% | 3.19 / 3.42 | 4.55 / 5.74 |
| 平移 6 × 3 像素 | 100% | 100% | 3.21 / 3.42 | 4.52 / 5.58 |
| 字号增大 4% | 50% | 100% | 2.61 / 2.90 | 4.57 / 5.77 |
| 字号减小 6% | 50% | 100% | 2.55 / 2.80 | 4.54 / 5.63 |
| 整块放大 8% | 50% | 100% | 23.78 / 28.69 | 4.46 / 5.17 |
| 整块缩小 8% | 50% | 100% | 2.56 / 2.85 | 4.54 / 6.03 |
| JPEG 质量 80 | 50% | 100% | 1.97 / 2.06 | 3.96 / 4.94 |
| JPEG 质量 55 | 50% | 100% | 1.97 / 2.10 | 3.96 / 4.95 |
| 模板缩至 791 × 92 再用 JPEG 质量 70 | 50% | 100% | 1.92 / 2.01 | 3.77 / 4.49 |
| 字号增大 4% 和模板 JPEG 质量 70 | 50% | 100% | 1.97 / 2.07 | 3.99 / 4.92 |
| **合计 2,880 组** | **60%** | **100%** | **2.54 / 23.78** | **4.40 / 5.42** |

精确方法拒绝了所有 1,440 次单处改动，同时漏掉 1,152 次同内容。表中的 50% 均来自该组全部返回不匹配。仅看只替换一个汉字、字母或数字的子集，两种方法均拒绝 960 次替换，原文命中分别为 192/960 和 960/960。精确查找的高分位耗时集中在整块放大场景，固定尺寸和已知颜色下仍适合优先使用。

## 小号金额的穷举检查

在 320 × 64 区域中绘制“结算金额 123.4x 元”，末位分别取 0 到 9。每个字号和条件比较全部 100 个有序对，其中 10 对相同，90 对不同。字体大小为 Android Paint 的像素值。开发时先测 16、20、24、32 像素，增加重心及灰度检查后加入 14、18、22、28 像素。额外的同尺寸小字复核通过 JVM 模拟的日/目一像素笔画间隔用例。修正前后本表的判定一致。

| 条件 | 精确同内容命中 | 轮廓同内容命中 | 精确误认不同数字 | 轮廓误认不同数字 |
| --- | ---: | ---: | ---: | ---: |
| 原尺寸无损 | 80/80 | 80/80 | 0/720 | 0/720 |
| 模板 JPEG 质量 55 | 0/80 | 80/80 | 0/720 | 0/720 |
| 模板 JPEG 质量 55 和字号增大 4% | 0/80 | 78/80 | 0/720 | 0/720 |

两次漏匹配分别是 14 像素的 `123.45` 和 18 像素的 `123.41`。轮廓方法同内容命中率 99.17%，精确方法 33.33%。总准确率分别为 99.92% 和 93.33%，后者受九成样本为不同数字影响。小区域的 P50 / P95 分别为轮廓 0.83 / 1.02 毫秒、精确 0.39 / 0.68 毫秒。

[复测步骤](../android/tests/phone/README.md) · [脱敏原始数值](../tests/redmi-matching-20261214.jsonl.gz) · [分类汇总](../tests/redmi-matching-20261214.json) · [校验与统计脚本](../android/tests/phone/matching_results.py)
