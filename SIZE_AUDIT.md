# 体积核验清单（预览分支）

> 约束：本文件及后续可选瘦身改动只位于 `feature/xhttp-transport` 预览分支；不从 `main` 直接修改。未经确认，不合并 `main`，不发布正式 Release。

## 1. 截图拆分

系统存储页显示：

- 总计：84.88 MB
- 应用大小：80.60 MB
- 用户数据：4.28 MB
- 缓存：745 KB

缓存很小，压缩空间主要在应用本体；4.28 MB 用户数据需单独核查 Room 数据库、MMKV 状态、日志、诊断归档、DNS/规则缓存。

## 2. 仓库配置核验

已开启：

- Release `isMinifyEnabled = true`
- Release `isShrinkResources = true`
- `libbox.so` 构建流程执行 `llvm-strip --strip-unneeded`

当前源码资源规模：

- `app/src/main/res`：约 664 KB
- `app/src/main/assets`：约 32 KB
- Kotlin/Java 源码目录：约 5.3 MB（源码体积不等同 APK 内 dex/so 体积）

图片资源不是首要怀疑对象；主要待核查对象是内核 `libbox.so`、DEX 和第三方 native 库。

## 3. 历史 APK 样本分布

历史样本只用于判断体积分布，不等同当前正式版：

| 样本 | APK 压缩后 | 解压后总量 | 主要条目 |
|---|---:|---:|---|
| v1.0.10 | 19.52 MB | 55.81 MB | `libbox.so` 45.59 MB、`classes.dex` 5.98 MB、`libmmkv.so` 0.70 MB |
| v1.1.6 | 18.21 MB | 51.46 MB | `libbox.so` 41.40 MB、`classes.dex` 6.01 MB、`libmmkv.so` 0.70 MB |
| v1.1.2 | 18.19 MB | 51.42 MB | `libbox.so` 41.40 MB、`classes.dex` 5.98 MB、`libmmkv.so` 0.70 MB |

历史样本只有 `arm64-v8a`：

- `libbox.so`
- `libmmkv.so`
- `libandroidx.graphics.path.so`

当前 Gradle 默认 ABI 列表同时包含 `arm64-v8a` 和 `armeabi-v7a`，但 CI 实际 `gomobile bind` 目标是 `android/arm64`；正式 APK/AAR 仍需复核没有残留 32 位 so。

## 4. 依赖使用核查

| 依赖 | 使用情况 | 处理建议 |
|---|---|---|
| Room | 实体、DAO、延迟记录、配置和状态持久化均有使用 | 先保留；只有实测体积压力明确后，才评估迁移到 MMKV/JSON |
| MMKV | VPN 状态、节点选择、运行时快照等多进程状态使用 | 保留；核查 native so 必要性 |
| ZXing | QR 扫码页面和扫码视图使用 | 保留；移除扫码入口后才可连带移除 |
| libsu | RootService、RootServiceConnection、透明代理前台服务使用 | 保留；彻底取消 Root 模式后才可评估移除 |
| OkHttp | 订阅和网络请求使用 | 保留 |
| SnakeYAML | Clash YAML 解析使用 | 保留 |
| Navigation / Coroutines / Compose | UI 导航、异步和界面状态使用 | 保留 |
| `material-icons-extended` | 大量 `Icons.Rounded.*` 使用 | R8 裁剪未用图标类；Release APK 实测后再判断是否替换核心图标集 |

## 5. 优先压缩方向

1. **内核 `libbox.so`**
   - 确认 slim patch 仍移除不需要的协议、入站/出站和传输实现。
   - 确认 Go 构建标签未带入未使用模块。
   - 复核符号表已 strip。
   - XHTTP 后续接入时，避免为单一传输拉入不必要的 QUIC、mux 或完整服务端依赖。

2. **DEX / Java/Kotlin 依赖**
   - 先测量 Release APK 中 `classes*.dex` 总体积。
   - 核查 `material-icons-extended` 实际保留的图标类；确认占比较大后再精简。
   - Room、ZXing、libsu 均有实际用途，不能仅凭依赖声明删除。

3. **ABI 残留**
   - 检查 Release APK 的 `lib/` 下是否只有 `arm64-v8a`。
   - 若存在 armeabi-v7a，再修正 ABI 拆分或 AAR 输入裁剪。

4. **资源与字符串**
   - `res`、`assets` 当前很小，优先级低于内核 so 和 DEX。
   - 可复核未使用 drawable、重复字符串和图片压缩，但预期收益有限。

5. **用户数据 4.28 MB**
   - 核查 Room 数据库、MMKV 文件、历史日志、诊断归档、DNS/规则缓存。
   - 清缓存不会删除配置数据库和节点备份；优化时区分可重建缓存与持久化用户数据。

## 6. 当前版本 APK 实测命令

本地当前工作区没有当前 APK 或 `libbox.aar`，精确 MB 拆分需 CI 产物：

```bash
unzip -l app-release.apk | sort -k1 -nr
mkdir -p apk-extract && cd apk-extract
unzip ../app-release.apk
du -ah lib res assets *.dex | sort -h
```

重点对比：

- `lib/arm64-v8a/libbox.so`
- 其他 native so
- `classes*.dex` 总体积
- `res/`、`assets/`
- 是否残留 32 位 ABI
