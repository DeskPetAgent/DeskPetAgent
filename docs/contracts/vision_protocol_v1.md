# 小 D 视觉协议 v1

[黄金向量](golden_vectors.json) 是两端共用的机器可读样例。`version = 1` 标识本契约与样例版本。现网 HTTP 没有据此协商版本。本文只规定视觉建议的公共子集，安全与执行权限遵循 [总体规划](../../PLAN.md#fast-brain)。

PC 每次只返回当前观察的一条建议。手机独立核验目标、风险、许可、遮罩和观察时效。R1 手动确认、R2 交还真人。首轮联调限 `LOCAL_ONLY + SHADOW`，禁止派发动作、推进确认或切换到云端。当前 Android 的 Hybrid 路径仍可能回退到文本客户端，不能据此宣称已满足仅本地要求。

## 1. HTTP 与私有头

带图请求使用 `POST /v1/chat/completions`。以 `messages` 中最后一条 user 消息的文本和内嵌脱敏图为输入。客户端从 `choices[0].message.content` 取单行 RIL。服务端设置凭据时检查 `Authorization: Bearer <token>`，缺失或错误返回 401。只含文本的连通性测试返回 `read!` 提示，不能验证带图链路。手机出端限明确授权的已配对私有 HTTPS 目的端，不得上传原始屏幕或受保护页面。

| HTTP 头 | PC 现有带图入口 |
| --- | --- |
| `X-XiaoD-Capture-Bounds` | 单个 `left,top,right,bottom`，全屏物理像素，ASCII 十进制整数。矩形须在屏幕内且宽高为正 |
| `X-XiaoD-Masked-Boxes` | 单个 JSON 数组，每项为同一全屏像素系下的四整数矩形。`[]` 表示没有附加框，不清除树和 OCR 中的遮罩 |
| `X-XiaoD-Observation-Id` | 观察标签，正常推理响应通过 `xiaod_meta.observation_id` 回显。标签不能证明响应仍有效 |
| `X-XiaoD-Private-Only` | `1`、`true`、`yes` 可开启私有协议错误处理，忽略首尾空白及大小写。不可关闭服务端已开启的保护 |

几何头重复、格式错误或越界时，PC 在推理前返回 HTTP 200、`«handoff!vision_protocol_error»` 和 `xiaod_meta.local_stop = invalid_observation_geometry`。私有模式下，模型输出编译失败也返回该交还行。关闭服务端私有默认值且无请求端强制开启时，编译失败可返回 422。该开关不保证所有网络错误都转换为 200。

目前 Android [视觉客户端](../../app/src/main/java/com/xiaod/agent/core/cua/CuaVisionRilClient.kt) 未发送上述四个私有头。PC 兼容入口允许省略几何头，旧推断路径标记 `capture_bounds_inferred`，最终交付复核会否决依赖猜窗的点击。按 [FB-04](../../TASKS.md#shadow) 联调时必须具有显式窗口边界。

## 2. 单步 RIL

每行用 `«` 和 `»` 包裹。禁止嵌套标记、控制字符、换行、解释文字及多条动作。`ril` 向量检查 [Android 单行解析器](../../app/src/main/java/com/xiaod/agent/core/cua/RilActionParser.kt) 与 PC 校验器的公共样例，不涵盖 Android 其他动词或多行回合。

| 模型窄 JSON | PC 编译结果与限制 |
| --- | --- |
| `{"a":"id","id":1}` | 本轮局部编号 1..99 查表。L1 用真实且可交互的节点编号 `«tap#42»`，范围 1..99999。缺失或禁用节点不得降级点击 |
| OCR 候选编号 | 无真实节点的 L2 用框中心 `«tap@750,650»`，各轴取两端均值向下取整 |
| `{"a":"xy","p":[200,300]}` | L3 编译为 `«tap@200,300»`，两个整数均须在 0..1000 内，含端点。L2、L3 都按像素操作处理 |
| `{"a":"scroll","d":"down","v":0.6}` | `«scroll!down,0.6»`。方向为 up、down、left、right。RIL 比例在 (0,1]，最多四位小数。生成用 GBNF 为 0.1 至 1.0 的十分位 |
| `{"a":"back"}` | `«back»` |
| `{"a":"abstain","why":"masked_privacy"}` | `«handoff!masked_privacy»` |
| `{"a":"check","s":"ok","id":0}` | 只读复核状态，禁止编译为动作 |

编译后仍需通过观察与交付检查。现有最终交付检查只可能放行有充分证据的 id 或 xy 点击建议，其余动作可解析也会被否决。交还原因的词法为 `^[a-z][a-z0-9_]{0,31}$`。模型允许的六项原因见 `abstainReasons`。

| 原因码 | 含义 |
| --- | --- |
| `masked_privacy` | 目标被隐私遮罩覆盖 |
| `target_missing` | 缺少目标 |
| `ambiguous_target` | 无法唯一定位或证据冲突 |
| `payment_page` | 支付或收银台 |
| `login_required` | 登录、密码或验证码 |
| `permission_dialog` | 系统权限申请 |
| `vision_protocol_error` | 网关本地交还，禁止作为模型主动拒答原因 |

## 3. 窗口坐标和遮罩

矩形顺序固定为 `[left, top, right, bottom]`。屏幕像素框转换到窗口千分坐标时，先减去窗口原点，按对应窗口宽高缩放至 1000。左、上向下取整，右、下向上取整，再裁剪到 [0,1000]。空框、无交集或无效窗口返回 `null`。

手机将有效的视觉坐标还原为全屏千分坐标。横轴公式为 `(left × 1000 + x × (right − left)) / screenWidth`，纵轴同理。取最近整数，半数向上。文本路径原有的全屏坐标不得再次映射。

遮罩标记固定为 `[MASKED_SECRET]`，原文不可推断或复述。树节点文本、描述及 OCR 中的标记和显式遮罩共同参与检查。对节点、OCR、直接坐标统一执行编译门禁。候选自身被标记、中心点或坐标落入遮罩（含边界），或候选框与遮罩有正面积交叠时，交还 `masked_privacy`。只贴边且中心在外不会单独触发编译器的面积判定，后续安全检查仍可拒绝。

## 4. 九元可信观察上下文（FB-04 目标）

`observationContext.trusted` 表示手机保管的快照，`mismatches` 提供每次只替换一个字段的反例。字段名和失效条件依据 [总体规划](../../PLAN.md#fast-brain)。表中类型用于跨语言测试，尚未定义额外 HTTP 头或线上序列化格式。

| 字段 | 向量类型 | 要核对的变化 |
| --- | --- | --- |
| `requestId` | 字符串 | 在途请求被替换 |
| `runId` | 字符串 | 会话切换 |
| `observationRev` | 整数 | 同窗口滚动或内容变化 |
| `foregroundPackage` | 字符串 | 前台应用切换 |
| `windowId` | 整数 | 活动窗口改变 |
| `hardStopGeneration` | 整数 | 急停 |
| `egressEpoch` | 整数 | 图像授权撤销或重开 |
| `routingModeEpoch` | 整数 | 路由模式切换 |
| `explicitCaptureBoundsPx` | 四整数数组 | 分屏、旋转、裁剪或窗口偏移 |

手机需在收包、采纳及未来真实执行前分别复核九字段的完整性、类型、值和当前状态。任一缺失、失配、过期或取消均丢弃。PC 回显与 `sourceLevel` 不能授予权限。即使完全匹配也须独立复查当前目标、风险和遮罩。

当前两端未传输完整九字段。Wave 1 只校验参考向量，未接入线上判断。现有授权代次保护和急停逻辑保持不变。

## 5. 两端如何复用

在 XiaoDVisionLab 根目录运行 `.venv\Scripts\python.exe -B -m pytest -q -p no:cacheprovider tests/test_vision_protocol_golden.py`。默认从同级 DeskPetAgent 读取本目录的 JSON。若仓库位置不同，用环境变量 `XIAOD_VISION_GOLDEN_VECTORS` 指向同一文件。测试使用合成图和内存中的模拟上游，不调用真实模型。

- `ril` 使用单行结果 `valid`。`compile` 复用 `candidates`，`masks` 省略时视为空，期望为 `ril` 或 `error`。
- `windowRects` 核对 PC 框转换。`windowPoints` 核对 Android 的 `mapVisionPointToScreenNormalized`，本波 Python 只运行整数参考计算。
- `gateway.cases` 按顺序保留头部键值对，允许构造重复头。`action` 是模拟上游应答，缺少它时不得调用上游。`meta` 仅列要断言的响应字段。
- `observationContext.cases` 基于 `trusted`，`drop` 删除字段，`replace` 替换字段，`expired` 和 `cancelled` 默认均为假。`matches` 只表示上下文核对结果。另对每个字段依次缺失和单独失配，两类结果均为拒收。
- Wave 2B 的 Kotlin/JVM 测试应直接读此文件，避免在两个仓库各维护一份样例。
