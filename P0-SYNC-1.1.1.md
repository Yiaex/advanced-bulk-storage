# Bulk cell sync regression · 1.1.1-dev

## English

The old component codec compressed the complete inventory into every relevant ItemStack payload. Compression did not guarantee the payload would fit either the decoder's NBT budget or the outer container packet. Several full cells could compound the problem. This is distinct from the fixed-value codec issue in 0.1.0-dev.

Inventory persistence and the registered component IDs are unchanged. For ordinary small inventories, `CellContentsStream` checks the actual encoded payload and the receiver's NBT accounting. For a large inventory it sends a signed, world-specific reference with bounded display data. Limits for this **one component** are 8 KiB compressed and 32 KiB of decoder NBT accounting. Full registry-aware item keys and exact quantities remain in the server-side stack. The network projection never becomes the authoritative inventory during a successful serverbound round trip.

The world stores immutable item definitions separately from quantity data. Repeated counts can use inline runs. Larger count tables use content-addressed pages of 256 entries. A signed reference can recover the original data after an in-memory cache miss. Hover samples prioritize larger counts. Unusually large item components can use the base item icon in the sample. The detailed inventory and creative copy keep the full key.

**Deployment:** update clients and server together and back up the whole world. Large creative-toolbar references are world-specific. A foreign reference, missing snapshot or missing signing key is rejected and can fail packet decoding. Copying an actual saved cell or backing up a world is different from copying a client-side toolbar reference. Retain `data/advanced_bulk_storage/snapshots` and its `world.key`. First-time snapshot encoding may involve synchronous hashing, compression and disk writes. The current release keeps snapshot files for old references and has no automatic disk reclamation.

## 中文

旧版在 ItemStack 同步时压缩整张盘。压缩率取决于物品组件，容器又可能同时包含多张盘，因此不能保证单盘解码预算和整包上限。这个原因与 0.1.0-dev 的固定空值编码器问题不同。

小盘直接同步。大盘只传存档签名的引用、必要的数量信息和有界预览。单盘库存组件最多传输 8 KiB 压缩数据，接收端的 NBT 计量上限为 32 KiB。服务端保留完整物品键、组件和 BigInteger 数量。v1、v2、v3 库存和已有组件 ID 均保持原样。首次计算或落盘仍有成本；缓存文件为了恢复旧的创造工具栏引用会保留，本版没有自动清理。

| 已复现问题 | 改动 | 自动化验证 |
| --- | --- | --- |
| 拔掉扩展过滤卡后，已打开的盘仍按旧规则收货 | 过滤缓存同时跟踪升级卡组件 | 同一库存实例立即拒绝失效规则 |
| 持续写入时，接口一直显示正在读取 | 预览任务固定本轮的键集合，分批读取，先返回已完成的结果，再刷新 | 连续写入时仍可得到预览，停止写入后数量收敛 |
| 白名单物品迁完，来源还剩其他物品时显示堵塞 | 按符合过滤条件且被目标拒收的库存判断 | 匹配项迁完、未匹配项保留、状态为已完成 |

管理器按库存和修订号共享排序结果，空搜索不复制整份列表。迁移器复用普通盘的键列表，将过滤扫描拆到多个调度周期，每次最多检查 256 个键。单次实际迁移仍可达到 2,147,483,647 件。

### 实际回归结果

最终构建的 57 项 NeoForge GameTest 全部通过。另用两个独立的游戏 JVM 在同一测试世界依次执行 57 项测试，两轮均通过。第一次将大盘的创造工具栏引用与预期库存保存在测试夹具中。完全停服再启动后，第二次读取上一进程留下的工具栏引用，通过实际创造槽位数据包编解码恢复服务端库存，逐项比对 4,096 个键、物品组件及精确数量，结果一致。

已覆盖四个等级的元件、AE2 与本 Mod 驱动器、非空盘容器包、两名查看者的容器交互、掉落物同步与拾取、Jade 库存预览、旧盘直接读取、9 MiB 单物品组件、超出 Long.MAX_VALUE 的数量及迁移守恒。GameTest 使用实际服务器逻辑和网络编解码器；真实整合包部分使用单机集成服和存档副本做 spark 对照。

### 使用与备份

- 客户端和服务端一起更新。请备份完整存档，保留 `data/advanced_bulk_storage/snapshots` 及其中的 `world.key`。物品本身的正常存档仍保存全量库存。
- 大盘的创造工具栏副本属于生成它的世界。跨存档粘贴这种引用、删除签名密钥或移动引用时遗漏快照，都会使服务端拒绝解析，可能导致这次连接断开。
- 单盘网络大小限制只覆盖本 Mod 的库存组件。其他 Mod 放在物品或数据包里的额外组件仍受原版网络限制。
- 本轮压力测试没有测量长期磁盘增长、所有第三方接口组合或真实多人网络延迟。数值和逐窗口采样见 [性能报告](./PERFORMANCE.md)。
