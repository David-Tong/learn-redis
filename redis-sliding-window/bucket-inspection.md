# 查看 Redis 中的限流桶

Redis 没有通用的“bucket 查询命令”；桶是应用根据时间组织数据的方式。本示例每个桶是一个普通字符串键：`rate_limit:{demo-user}:<桶编号>`，值为该桶中放行的请求数。桶编号是 Redis 服务器 Unix 毫秒时间除以窗口毫秒数后向下取整。

先运行 README 中的程序，再查看匹配键：

```powershell
docker exec redis-sliding-window redis-cli --scan --pattern 'rate_limit:*'
```

把输出中的完整键替换到以下命令中：

```powershell
docker exec redis-sliding-window redis-cli GET 'rate_limit:{demo-user}:123456'
docker exec redis-sliding-window redis-cli PTTL 'rate_limit:{demo-user}:123456'
docker exec redis-sliding-window redis-cli TYPE 'rate_limit:{demo-user}:123456'
docker exec redis-sliding-window redis-cli TIME
```

`GET` 返回计数，`PTTL` 返回剩余毫秒数（`-2` 表示键不存在，`-1` 表示没有过期时间），`TYPE` 应为 `string`。键会自动过期，所以可能在两条命令之间消失。`TIME` 返回 Redis 服务器的秒和微秒，可用于确定当前桶编号。

示例中每次判断会读取当前桶和上一桶；仅看某一个桶的计数不能直接得到当前的滑动窗口估算值。程序输出还包含上一桶权重，便于观察计算。`SCAN` 是增量遍历，结果可能随数据变化而变化；生产环境应限制扫描频率，并避免使用会阻塞服务器的 `KEYS *`。Redis Cluster 中要分别扫描各主节点。

如果你说的 bucket 是令牌桶、哈希字段、云服务存储桶或其他系统里的概念，具体查看方法取决于它的实现和键结构。
