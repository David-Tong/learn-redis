# Redis 滑动窗口计数器限流

这个示例使用 Java、Redis 和 Lua 实现滑动窗口计数器：每 10 秒最多估算允许 5 个请求。Lua 脚本在 Redis 中原子地读取计数、判断和递增，因此多个程序实例可以共享限额。

Lua 代码位于 `src/main/resources/sliding-window.lua`，由 Compose 初始化服务注册为 Redis Function。Java 使用 `FCALL` 按函数名调用，无需部署脚本。Redis Function 随 Redis 数据持久化；修改 Lua 文件后重新执行 `docker compose up redis-init` 以更新函数。

## 准备

需要 Docker、Docker Compose、JDK 17 及 Maven。在本目录启动本地 Redis：

```powershell
docker compose up -d
```

启动后检查初始化服务日志：`docker compose logs redis-init`。成功时输出函数库名 `rate_limiter`；若加载失败，应修复错误并重新运行 `docker compose up redis-init`，再启动 Java。

如果端口被占用，可将 `compose.yaml` 的端口映射改为 `127.0.0.1:6380:6379`，运行程序前设置 `$env:REDIS_PORT = "6380"`。本示例仅用于本地学习，未配置认证。

Compose 配置启用了 AOF 持久化（`appendonly yes`），并使用命名卷 `redis-data` 保存 Redis 的 `/data` 目录。默认每秒同步一次（`appendfsync everysec`），异常断电时可能丢失最近约一秒的写入。重启或重建容器后，Redis 会从卷中的 AOF 文件恢复数据；限流桶的过期时间仍然生效，过期的计数不会长期保留。这个卷位于 Docker 管理的存储中，并非独立备份。

在本目录执行：

```powershell
mvn compile exec:java "-Dexec.mainClass=example.SlidingWindowDemo"
```

程序每 0.5 秒发一个请求，共模拟 60 次，运行约 30 秒。输出 `allowed=true` 表示放行，`false` 表示限流。默认连接 `localhost:6379`，可通过 `REDIS_HOST` 和 `REDIS_PORT` 修改。多次运行可能受到前一次计数影响；等待窗口过期即可。

代码和 Lua 脚本的逐步讲解见 [Java 滑动窗口限流代码说明](java-code-explained.md)。

## 工作原理

时间按 10 秒划分为桶。估算当前滑动窗口的请求数为：`当前桶计数 + 上一桶计数 × 上一桶在滑动窗口中的占比`。若加上本次请求后超过上限则拒绝，否则递增当前桶。被拒绝的请求不计数。脚本使用 Redis 服务器时间，桶键在首次写入后两倍窗口时间自动过期。

这是一种近似算法：它假定上一桶内的请求均匀分布，突发流量可能导致估算偏差，不能保证任意精确 10 秒区间内严格不超过 5 次。需要严格限制时应考虑记录每次请求时间的滑动日志。示例键包含 Redis Cluster 的哈希标签，但动态生成的桶键不适合作为直接用于 Redis Cluster 的生产实现；生产环境还需考虑身份隔离、故障策略与认证。

Redis Functions 是适合集中管理服务端逻辑的机制，但本项目仍是教学示例，并非开箱即用的企业级限流服务。生产部署还需要参数和身份校验、TLS 与 ACL、超时和故障策略、监控、容量规划、高可用及 Cluster 键设计；部署函数时也要规划版本、回滚和权限隔离。

查看计数和桶的方法见 [Redis 桶排查](bucket-inspection.md)。

停止并删除示例容器和网络，保留持久化数据：

```powershell
docker compose down
```

如需同时删除持久化数据，执行 `docker compose down -v`；此操作会删除该 Compose 项目的数据卷。
