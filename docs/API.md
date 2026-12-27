# 本地 8081 接口使用说明

> 适用于本 fork（`dev.kroma.open.hex`）。上游 Kroma 没有这个接口。
> [English summary at the bottom](#english-summary)

App 启动后会在本机回环地址开一个 HTTP 服务：

```
http://127.0.0.1:8081
```

- 只绑定 `127.0.0.1`，局域网/外网访问不到；
- 默认端口 **8081**，可在 **设置 → 接口端口** 修改（1024–65535，保存后自动重启服务）；
- 生成复用 App 的生成流程，参数没给时用 App 当前设置。

## 1. 前提

1. App 至少打开过一次（接口依赖主界面实例）；
2. 进程活着——App 在后台可以，但被划掉/系统回收后接口会返回 `Kroma is not running`；
3. 建议打开 **设置 → 用 1×1 小窗保活**，避免 ColorOS 等系统把进程冻住；
4. 8081 没有被别的 App 占用（例如 Local Dream），被占时在设置里换端口。

## 2. 端点

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/`、`/status` | 状态 JSON |
| GET | `/props` | App 当前参数 |
| POST | `/generate` | 生图，SSE 流式返回 |
| GET | `/last.png` | 上一张生成结果（PNG 原图） |
| OPTIONS | 任意 | 204 + CORS 头 |

### `/status`

```json
{
  "status": "ok",
  "app": "Metheus-Qing",
  "version": "0.12.0-hex.19",
  "port": 8081,
  "lan": false,
  "activity": true,
  "busy": false,
  "generating": false
}
```

### `/props`

```json
{
  "model": "anima",
  "steps": 10,
  "width": 1024,
  "height": 1024
}
```

## 3. `POST /generate`

请求体（JSON）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `prompt` | string | 必填 |
| `steps` | int | 不传/0 用 App 当前值 |
| `seed` | long | 不传随机 |
| `width` + `height` | int | 同时给才生效；不传用 App 当前尺寸 |
| `size` | int | 正方形边长（256–2048） |
| `model` | string | `krea` / `anima` / `moss` / `klein` / `klein9` / `zimage` / `sdxl`；不传用 App 当前模型 |
| `loras` | array | 可选。`["名"]`（强度 100）或 `[{"name":"名","pct":80}]`；**不传则继承 App 当前加载的 LoRA** |
| `aspect_ratio` | string | 如 `"9:16"`；App 的七个常用比例用其档位尺寸，其它按长边 1344、16 的倍数换算 |
| `sampler` / `scheduler` | string | **只对本次生效**（不改 App 设置）。sampler：`turbo8`/`turbo4`（仅 MOSS）、`er_sde`、`euler`、`euler_ancestral`、`dpmpp_2m`、`dpmpp_2m_sde`、`res_multistep`、`uni_pc`；scheduler：`simple`、`karras`、`linear`、`exponential`、`normal`、`sgm_uniform`、`beta`。写错忽略。MOSS 选 `turbo4`/`turbo8` 时会加载对应蒸馏 LoRA（固定 euler/simple/shift 5/CFG 1） |
| `cfg` | number | 可选。只对本次生效的 CFG（0.1–50；不传用 App/模型默认。MOSS turbo 采样器固定 CFG 1，此字段不覆盖） |
| `negative_prompt` | string | 可选。只对本次生效的负面提示词（CFG > 1 时生效；turbo 采样器无负面） |
| `resolution_sum` | int | 1024–4096、64 的倍数；App 端会再校验。见下面的「提示词比例识别」 |
| `format` | string | `"jpeg"` = complete 的 `image` 是 JPEG base64（并带 `"img":"jpeg"`）；不传 = 裸 RGB base64（旧行为） |
| `init_image` | string | 可选。起始图 PNG/JPEG/WebP 的 base64（也接受 `data:image/...;base64,` 前缀）→ img2img / 局部重绘 / 扩图。支持 img2img 的模型：Krea 2 / Anima / Klein / Klein 9 / MOSS |
| `mask` | string | 可选，需同时给 `init_image`。局部重绘蒙版（PNG，白=重画、黑=保留，尺寸可不同于起始图，按同一铺满/适配规则放置） |
| `denoise` / `denoise_strength` | int / number | 可选。起始图重绘强度：`denoise` 0–100；`denoise_strength` 写 0–1 分率（0.6＝60%）或大于 2 的百分数；不传默认 60 |
| `fit` | bool | 可选。仅 `init_image`：`true`＝扩图（把起始图缩进本次宽高内，其余区域重画）；默认 `false`（铺满裁切） |
| `reference_image` | string | 可选。参考图 base64（同 `init_image` 格式）：MOSS 模型＝第 1 张参考图（SnapRef Moss v4：同一角色多视角 / 多人分别角色 / 只参考画风，见 `reference_mode`）；其它可编辑模型（Klein/Mage-Flow 等）＝单张编辑参考图 |
| `reference_mask` | string | 可选，仅 MOSS 参考：第 1 张参考图的 PNG 蒙版（白=保留该角色区域、黑=背景忽略保留），按该参考图同尺寸绘制；`style` 模式下忽略 |
| `reference_masks` | array | 可选，仅 MOSS 参考：与各参考图一一对应的蒙版 base64 数组（顺序同参考图：给了 `reference_image` 则第 0 项对应它，`reference_images[i]` 对应其后）；该项为 `null` 或空字符串时退回 `reference_mask`（仅第 1 张） |
| `reference_strength` | number | 可选，仅 MOSS 参考：参考强度，0–2 分率（1.0＝100%，App 界面档位 0.25–2.0）或大于 2 的百分数；默认 1.0，对本次所有参考图统一生效 |
| `reference_images` | array | 可选。编辑模型的 1–3 张参考图 base64 数组（Klein / Mage-Flow 等）。MOSS 模型：第 2–4 张参考图（与 `reference_image` 按顺序合计最多 4 张） |
| `reference_mode` | string | 可选，仅 MOSS：`character`（默认，同一角色的一张或多张视角图合并为一份参考）、`separate`（分别角色：每人一张，2 张以上生效，需要 v4 适配器的多人 bank）、`style`（整张图只提供画风，不用蒙版）。别名：`multi`/`multi_character` = `separate`；`reference_mode` 未给且 `multi_character: true` 时按 `separate` |

尺寸写法优先级：`width`+`height` > **提示词里的比例**（需 App 端开关，见下）> `size` > `aspect_ratio` > App 当前分辨率。同时给了 `width` 和 `height` 时以它们为准。

**媒体字段是请求自包含的**：带 `init_image` / `reference_image` / `reference_images` 的请求只使用请求里的图（写入 `cache/api_media/` 临时文件）；**不会**继承 App 界面上当前选的起始图或参考图，未带这些字段的请求也不会用到界面上的图。`hex_minimal` 同样可以携带参考图字段。单张图解码后上限 12 MB（整请求上限 32 MB）；`reference_image` / `reference_images` 建议先压到 ≤1024 长边 JPEG。

**极简**：只给 `prompt`，其余全部继承 App 当前设置。

### 提示词比例识别与 `resolution_sum`

App 尺寸卡里有 **「按提示词里的比例出图」开关**（默认关）与 **「分辨率和」滑块**（1024–4096，默认 2048）。

- 开关**关闭**（默认）：提示词里的比例、请求里的 `resolution_sum` 都**不生效**，一切按原有逻辑。
- 开关**打开**：从提示词（原文）里找比例，只认白名单 `1:1、1:2、2:1、2:3、3:2、3:4、4:3、4:5、5:4、9:16、16:9、21:9、9:21`，写法支持 `:` `：` `比`（两侧可空格）；多个取最后一个；`12:30` 这类时间/日期不认。
  - 有比例：本次宽高 = 该比例 + 分辨率和算出（宽高 64 的倍数、比例优先、和允许最多多 128）。2048+9:16 → 768×1344，3072+16:9 → 1984×1152。
  - 分辨率和优先级：请求的 `resolution_sum`（有效时）> App 滑块 > 2048。
  - 比例优先级：**提示词比例 > 请求的 `aspect_ratio` > App 当前比例**。只对这张图生效，不改 App 保存的设置。
  - 宽高仍会过模型上限（单边 ≤2048、面积 cap、SDXL 适配等），以响应里的为准。

示例：

```bash
curl -N -s -X POST http://127.0.0.1:8081/generate \
  -H 'Content-Type: application/json' \
  -d '{"prompt":"1girl, solo, cherry blossoms"}'
```

带参考图（MOSS 角色参考 + 起始图 img2img）的请求片段：

```json
{
  "prompt": "1girl, solo, cherry blossoms",
  "model": "moss",
  "steps": 8,
  "reference_image": "data:image/jpeg;base64,/9j/4AAQ...",
  "reference_strength": 1.0,
  "reference_mask": "data:image/png;base64,iVBORw0KGgo...",
  "init_image": "data:image/jpeg;base64,/9j/4AAQ...",
  "mask": "data:image/png;base64,iVBORw0KGgo...",
  "denoise_strength": 0.6,
  "fit": false
}
```

只给参考图、不给 `init_image` 时就是「参考图生图」：App 用 SnapRef Moss v4 逐张读取参考图、把各张的 K/V 合并成一份联合参考后再画新图（MOSS 模型；首次调用需已在 App 的 MOSS 参考图框里下载 SnapRef 与 MOSS VAE 编码器，否则会返回错误说明；只有旧单 bank（character）权重时，`style` / `separate` 请求不再报错，按同一角色权重读取并记日志）。读取结果缓存在 App 缓存目录的 `moss_bundle/snapref/cache/` 下，按图片内容、模型、LoRA 与 bank 命名，同一张图再次使用不再重复读取；每张最多约 1 GB，本次用不到的缓存会在下一次生成时清掉。
说明：引擎每次只读一套适配器权重（一个 bank）；v4 节点的「Character & Style」「Mix」需要同时做两路独立读取，这里不支持，每张参考图的单独权重与 fidelity 也不支持。

## 4. 响应（SSE）

`Content-Type: text/event-stream`，每条 `data: <json>`，事件之间空行。

### progress

```json
{"type":"progress","step":4,"total_steps":10,"percent":40}
```

### complete

```json
{"type":"complete","image":"<base64>","width":768,"height":1344,"seed":123456,
 "generation_time_ms":26017,"img":"jpeg","app_seconds":19.3,
 "text_encoder_s":7.4,"refiner_s":0.5,"dit_s":8.5,"vae_s":2.8,"prompt_tokens":24}
```

- **`image` 默认是裸 RGB**：每像素 3 字节，逐行排列，无 alpha、无行填充。1024×1024 对应 base64 长度约 4,194,304 字符。
- 请求带 `"format":"jpeg"` 时 `image` 是 JPEG 的 base64（小约 10 倍），并带 `"img":"jpeg"`。
- `generation_time_ms` 计到**图片写盘完成**；`app_seconds` / `text_encoder_s` / `refiner_s` / `reference_s` / `dit_s` / `vae_s` / `prompt_tokens` 是与 App 图片信息面板同口径的阶段耗时（`hex.18+`）。

### error

```json
{"type":"error","message":"..."}
```

生成过程中的失败（参考图读取失败、空间不足、模型文件缺失等）会把原因写进 `message`；没有具体原因时是 `generation failed`。被停止时是 `stopped`。

## 5. 示例代码

### 5.1 存成 PNG（Python，纯标准库）

```python
import base64, json, struct, zlib, urllib.request

def save_png(path, rgb, w, h):
    raw = b''.join(b'\x00' + rgb[y*w*3:(y+1)*w*3] for y in range(h))
    def chunk(t, d):
        c = t + d
        return struct.pack('>I', len(d)) + c + struct.pack('>I', zlib.crc32(c) & 0xffffffff)
    png = (b'\x89PNG\r\n\x1a\n'
           + chunk(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, 2, 0, 0, 0))
           + chunk(b'IDAT', zlib.compress(raw))
           + chunk(b'IEND', b''))
    open(path, 'wb').write(png)

req = urllib.request.Request(
    'http://127.0.0.1:8081/generate',
    data=json.dumps({"prompt": "1girl, solo, cherry blossoms"}).encode(),
    headers={'Content-Type': 'application/json'})
with urllib.request.urlopen(req, timeout=1800) as r:
    for line in r:
        line = line.decode('utf-8').strip()
        if not line.startswith('data: '):
            continue
        ev = json.loads(line[6:])
        if ev['type'] == 'progress':
            print(f"\r{ev['percent']:3d}%", end='', flush=True)
        elif ev['type'] == 'complete':
            save_png('out.png', base64.b64decode(ev['image']), ev['width'], ev['height'])
            print(f"\ndone: {ev['width']}x{ev['height']} seed={ev['seed']}")
        elif ev['type'] == 'error':
            print('\nerror:', ev['message'])
```

### 5.2 浏览器（JS，canvas 还原）

```js
const r = await fetch('http://127.0.0.1:8081/generate', {
  method: 'POST',
  headers: {'Content-Type': 'application/json'},
  body: JSON.stringify({prompt: '1girl, solo'})
});
const rd = r.body.getReader(), dec = new TextDecoder();
let buf = '';
for (;;) {
  const {done, value} = await rd.read();
  if (done) break;
  buf += dec.decode(value, {stream: true});
  const lines = buf.split('\n'); buf = lines.pop();
  for (const line of lines) {
    if (!line.startsWith('data: ')) continue;
    const ev = JSON.parse(line.slice(6));
    if (ev.type === 'complete') {
      const bin = atob(ev.image), arr = new Uint8Array(bin.length);
      for (let i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
      const cv = document.createElement('canvas');
      cv.width = ev.width; cv.height = ev.height;
      const cx = cv.getContext('2d');
      const img = cx.createImageData(ev.width, ev.height);
      for (let k = 0; k < ev.width * ev.height; k++) {
        img.data[k*4]   = arr[k*3];
        img.data[k*4+1] = arr[k*3+1];
        img.data[k*4+2] = arr[k*3+2];
        img.data[k*4+3] = 255;
      }
      cx.putImageData(img, 0, 0);
      document.body.appendChild(cv);
    }
  }
}
```

## 6. 并发与排队

**同一时间只画一张**：接口与界面生成共用一把锁，但同时到达的 `/generate` 请求不再直接报错，而是**先来先到排队**（小手机正文生图一轮会同时发多张）：

- 请求先解析（坏请求 / 空提示词 / 参考文件缺失立即返回 `error`，不占排队位置）；能解析的领号排队，轮到它、且没有接口任务或界面生成在跑时才开始画；排队最多等 30 分钟，超时返回 `{"type":"error","message":"timed out waiting in queue"}` 并离开队列；
- 排队期间 HTTP 连接保持，约每秒收到一条 `progress` 心跳：

  ```json
  {"type":"progress","step":0,"total_steps":8,"percent":0,"queued":true,"queue_position":1}
  ```

  `queued: true` 表示还在排队，`queue_position` 是它在等待队列里的位次（1 = 下一个就是它）。正式开画后仍是原来的 `progress`（不带 `queued`），随后 `complete` 或 `error`；
- 最多 16 个请求同时等待，再多返回 `{"type":"error","message":"busy: 16 requests are already waiting"}`；
- 每个请求的起始图 / 参考图 / 蒙版写在 `cache/api_media/q…/` 各自的目录里，排队与生成互不覆盖，请求结束后删除；
- 界面正在生成时接口请求同样排队等它结束；单个请求排队后开始画的 30 分钟超时只结束连接，不打断仍在跑的生成（媒体文件在那次生成收尾时删除）；
- 客户端断开时（排队中）该请求会自动离开队列；已经开画后客户端断开不会打断生成。排队心跳只是保活，**不会延长客户端自己的总超时**：请把单次请求的超时设到 ≥30 分钟，或改成按收到事件重置的空闲超时。

## 7. 排错

| 现象 | 原因 / 处理 |
|---|---|
| `connection refused` | App 没运行，或服务没起来（重新打开 App） |
| `Kroma is not running` | 界面被销毁/进程被回收，先打开 App |
| `busy: … already waiting` | 排队已满（16 个在等），稍后再试 |
| 一直无数据 | 模型加载中；排队中会有 `queued: true` 的 progress 心跳，客户端超时设长（≥30 分钟） |
| `timed out waiting in queue` | 排队等满了 30 分钟（前面一直有生成在跑），稍后重试 |
| `generation failed` | 生成失败且没有具体原因；有原因时 error 的 message 会直接写出（如参考图读取失败） |
| 尺寸不对 | 超出模型限制时按 App 规则修正，以 `complete` 返回的宽高为准 |
| 端口被占用 | 设置 → 接口端口，换一个 |

## 8. 与其它实现的差异

| | LocalDream / HexAnima | 本接口 |
|---|---|---|
| 端口 | 8081 | 8081（可改） |
| `image` | 裸 RGB base64 | 同 |
| 额外 | — | `/props`、`/last.png` |
| 参数继承 | 部分 | 没给就用 App 当前值 |

---

## English summary

A local HTTP API for this fork: `http://127.0.0.1:8081` (configurable in Settings).

- `GET /status`, `GET /props`, `GET /last.png`
- `POST /generate` with JSON `{prompt, steps?, seed?, width?, height?, size?, model?}` → SSE
  (`progress` / `complete` / `error`); only `prompt` is required, everything else falls back to the app's current settings
- Optional image inputs (base64 or `data:` URL): `init_image` + `mask` + `denoise`/`denoise_strength` + `fit` (img2img / inpaint / outpaint), `reference_image` / `reference_images` (MOSS: 1–4 SnapRef references; Klein/Mage-Flow: 1–3 edit references) + `reference_mask` / `reference_masks` + `reference_mode` (`character` same character / `separate` one per person / `style`) + `reference_strength`. Request media is self-contained: the app's on-screen start/reference pictures are neither used nor modified. MOSS reads one SnapRef bank per pass, so Character & Style / Mix (two simultaneous readers), per-card weights and fidelity are not available
- `complete.image` is **raw RGB** (3 bytes per pixel, no alpha), like LocalDream; `/last.png` serves the PNG file
- One generation at a time; the app must have been opened once and its process must be alive (enable the 1×1 keep-alive window). Concurrent `/generate` requests queue first-come-first-served (up to 16 waiting, at most 30 minutes of waiting): while queued the client gets `progress` heartbeats with `"queued":true,"queue_position":N` about once a second, then the normal progress events, `complete` or `error`. Heartbeats keep the connection alive but do not extend a client's own total timeout; use a timeout of 30 minutes or more, or an idle timeout reset on each event. Error messages carry the failure reason when there is one (reference unreadable, not enough space, stopped, ...), otherwise `generation failed`. Reference reads are cached by picture content, model, LoRAs and bank (up to about 1 GB per picture); caches not used by a pass are deleted at its start
