# Java 滑动窗口限流代码说明

本文对应 [SlidingWindowDemo.java](src/main/java/example/SlidingWindowDemo.java)。程序模拟同一个用户连续发送请求，使用 Redis 保存计数，并决定每个请求是否放行。启动方法见 [README](README.md)。

## 整体流程

1. Compose 初始化服务把 Lua 文件注册到 Redis，创建 `rate_limiter` 函数库和 `sliding_window` 函数。
2. Java 连接 Redis，循环模拟 60 次请求，每次通过 `FCALL` 传入函数名、用户键前缀、窗口长度和上限。
3. Redis 脚本读取当前桶和上一桶的计数，估算最近一个窗口内的请求数，决定放行还是拒绝。
4. Java 打印返回值，每次请求后等待 500 毫秒。函数未部署或 Redis 不可用时，示例抛出异常。

## 连接 Redis

`JedisPooled` 是 Jedis 提供的 Redis 客户端，负责管理连接。代码从环境变量 `REDIS_HOST` 和 `REDIS_PORT` 读取地址，默认分别为 `localhost` 和 `6379`。`try (...)` 会在程序结束或发生异常时关闭客户端。端口必须是有效的整数；连接失败等异常在这个演示程序中会向外抛出。

## 部署和调用 Redis Function

Lua 代码保存在 [sliding-window.lua](src/main/resources/sliding-window.lua)。Compose 的 `redis-init` 服务等待 Redis 健康后执行 `FUNCTION LOAD REPLACE`，将函数库注册到 Redis。函数随 Redis 数据持久化，Java 不负责部署。

```java
redis.fcall("sliding_window", List.of("rate_limit:{demo-user}"), List.of("10000", "5"));
```

`fcall` 的第二个参数传给函数的 `keys`，第三个参数传给 `args`。函数声明为 `function(keys, args)`；它们不同于旧式 `EVAL` 脚本中的全局 `KEYS` 和 `ARGV`。Lua 的数组下标从 1 开始：

| Lua 参数 | 值 | 用途 |
| --- | --- | --- |
| `keys[1]` | `rate_limit:{demo-user}` | 示例中的键前缀 |
| `args[1]` | `10000` | 窗口长度，单位为毫秒 |
| `args[2]` | `5` | 请求上限 |

### `keys[1]` 从哪里来？

它由 Java 调用 `fcall` 时传入。第二个参数 `List.of("rate_limit:{demo-user}")` 是键列表；Jedis 将列表交给 Redis，Redis 把它传给函数的 `keys` 参数。第一个值通过 `keys[1]` 读取：

```text
Java 的键列表                         Lua 脚本
List.of("rate_limit:{demo-user}")  →  keys[1]
```

所以本例的 `keys[1]` 值是 `rate_limit:{demo-user}`，并不是 Lua 自动生成的。第三个参数列表同理传给 `args`。

例如桶编号为 `100` 时，函数用 `keys[1] .. ':' .. bucket` 拼出实际桶键 `rate_limit:{demo-user}:100`。示例动态拼接实际键，是单机演示中的简化方式；函数应显式接收实际访问的键，Cluster 场景尤其需要注意。这里的 `keys` 参数与 Redis 的 `KEYS` 查询命令不是同一个概念。

把读取、判断和递增放在同一个脚本中，可以让 Redis 原子地执行这段操作：其他客户端的命令不会在脚本执行中间插入，避免多个请求同时读到旧计数后都放行。

## 滑动窗口估算

### 为什么要读取上一桶？

最近 10 秒的滑动窗口通常横跨当前桶和上一桶。如果只读取当前桶，就会漏掉上一桶中仍属于最近 10 秒的请求。例如，每个桶长 10 秒，现在是 12:00:14：

```text
上一桶：   12:00:00 ────────── 12:00:10
当前桶：                        12:00:10 ────────── 12:00:20
滑动窗口：           12:00:04 ────────── 12:00:14
```

最近 10 秒包含上一桶的后 6 秒，以及当前桶已经过去的 4 秒。因此，代码用上一桶计数的 60% 加上当前桶的全部计数来估算。例如上一桶有 5 次请求、当前桶有 2 次，估算结果是 `5 × 60% + 2 = 5` 次。

桶里只保存总数，没有保存每次请求的具体时间，所以这里假设请求在上一桶内均匀分布。随着时间推进，上一桶的权重逐渐从 100% 降到接近 0%，避免桶切换时计数突然归零。

### 计算公式

当前桶中已经过去的时间是 `ms % window`，上一桶仍落在最近一个窗口中的比例为：

```text
weight = 1 - (ms % window) / window
estimate = 当前桶计数 + 上一桶计数 × weight
```

例如窗口为 10 秒，当前桶已过去 4 秒，则上一桶权重是 0.6。如果当前桶有 2 次、上一桶有 4 次，估算值是 `2 + 4 × 0.6 = 4.4`。脚本判断 `estimate + 1 > limit`；上限为 5 时，本次请求会被拒绝。等于上限时则允许。

这是近似值：它假设上一桶的请求均匀分布，实际突发请求可能集中在某一部分。因此该方法不能保证任意精确的 10 秒区间内严格不超过 5 次；需要严格计数时，可考虑保存每次请求时间的滑动日志。

## Lua 脚本逐段分析

下面按 Lua 文件的执行顺序说明。Redis 执行脚本时，其他客户端的命令不会插入执行过程；但原子执行不等于事务回滚，如果脚本在写入之后发生错误，之前的写入不会自动撤销。

### 1. 获取 Redis 服务器时间

```lua
local now = redis.call('TIME')
local ms = now[1] * 1000 + math.floor(now[2] / 1000)
```

`redis.call` 在脚本中执行 Redis 命令。`TIME` 返回 Unix 秒数和当前秒内的微秒数；第二行将它们转换成毫秒。使用 Redis 服务器时间，使连接同一个 Redis 的应用实例使用统一的时间来源。

### 2. 读取参数并确定桶

```lua
local window = tonumber(args[1])
local limit = tonumber(args[2])
local bucket = math.floor(ms / window)
local current = keys[1] .. ':' .. bucket
local previous = keys[1] .. ':' .. (bucket - 1)
```

`args[1]` 和 `args[2]` 分别是窗口毫秒数和请求上限，`tonumber` 将字符串转换为数字。`math.floor` 向下取整，得到当前固定时间桶的编号。Lua 的 `..` 用来拼接字符串：例如前缀为 `rate_limit:{demo-user}`、桶编号为 `100` 时，当前桶键以 `:100` 结尾，上一桶键以 `:99` 结尾。

示例传入固定的有效参数，没有做参数校验；实际接收外部配置时，应确保窗口为正整数、上限合理，并控制用户标识的生成方式。

### 3. 读取两个桶的计数

```lua
local count = tonumber(redis.call('GET', current) or '0')
local old = tonumber(redis.call('GET', previous) or '0')
```

`GET` 读取字符串计数。桶不存在时，`or '0'` 使用零作为默认值；随后 `tonumber` 将值转成数字。`count` 是当前桶中已放行的请求数，`old` 是上一桶中已放行的请求数。

### 4. 计算权重并判断请求

```lua
local weight = 1 - (ms % window) / window
local estimate = count + old * weight
if estimate + 1 > limit then
    return {0, count, old, math.floor(weight * 1000)}
end
```

逐行来看：

1. `ms % window` 计算当前桶已经过去的毫秒数。例如窗口为 10000 毫秒、当前桶已过去 4000 毫秒，结果就是 `4000`。
2. `(ms % window) / window` 得到当前桶已经过去的比例，本例为 `0.4`。用 `1` 减去这个比例，得到上一桶仍覆盖在滑动窗口中的比例 `weight = 0.6`。它从桶开始时的 `1` 逐渐下降到接近 `0`。
3. `old * weight` 按这个比例估算上一桶中仍属于滑动窗口的请求数；再加上当前桶计数 `count`，得到估算值 `estimate`。例如 `old = 4`、`count = 2` 时，估算值是 `2 + 4 × 0.6 = 4.4`。
4. `estimate + 1 > limit` 把本次请求也算进去，判断是否超过上限。若上限为 5，上例中 `4.4 + 1 > 5`，所以拒绝；如果相加后恰好等于上限，则允许。
5. `return {0, count, old, math.floor(weight * 1000)}` 立即结束脚本。`0` 表示拒绝；其余值用于观察当前桶、上一桶和权重。`math.floor` 对乘以 1000 的权重向下取整，例如 `0.6` 返回为 `600`。被拒绝的请求不会增加计数。

这里的估算假定上一桶内请求均匀分布，不能保证严格的滚动窗口上限。

### 5. 放行后递增并设置过期时间

```lua
count = redis.call('INCR', current)
if count == 1 then
    redis.call('PEXPIRE', current, window * 2)
end
return {1, count, old, math.floor(weight * 1000)}
```

逐行来看：

1. `redis.call('INCR', current)` 执行 Redis 的 `INCR` 命令，把当前桶的计数加一并返回新值，再赋给 `count`。键不存在时，Redis 从零开始递增，结果为 `1`。
2. `if count == 1 then` 检查递增后的值。对于本示例正常创建和维护的桶，结果为 `1` 表示这次请求首次创建了桶，需要设置过期时间。
3. `redis.call('PEXPIRE', current, window * 2)` 为桶设置以毫秒为单位的 TTL。窗口为 10000 毫秒时，TTL 是 20000 毫秒，从首次写入开始计算。只有 `count == 1` 时执行，因此后续递增不会刷新 TTL；桶在成为上一桶期间仍有足够时间参与计算。
4. `end` 结束 `if` 判断；无论是否刚创建桶，放行路径都会继续执行下面的 `return`。
5. `return {1, count, old, math.floor(weight * 1000)}` 结束脚本。`1` 表示放行；这里的 `count` 已包含本次请求，`old` 是上一桶计数，最后一个值是用于展示的整数权重。

返回数组依次表示放行标志、当前桶计数、上一桶计数和乘以 1000 后向下取整的权重。权重截断只用于返回展示；判断使用原始权重。被拒绝时返回的当前桶计数不包含本次请求，放行时则包含。

Java 将返回值转换为 `List<Long>`：

| 下标 | 含义 |
| --- | --- |
| 0 | `1` 表示放行，`0` 表示拒绝 |
| 1 | 当前桶计数；放行时包含本次请求 |
| 2 | 上一桶计数 |
| 3 | 上一桶权重乘以 1000 后向下取整，输出时除以 `1000.0` |

Redis 会自动清理过期桶，物理删除可能稍晚于到期时间。查看桶和剩余有效期的方法见 [Redis 桶排查](bucket-inspection.md)。

### 执行和部署边界

Redis Function 与 `EVALSHA` 的脚本缓存不同：函数库随 Redis 数据持久化，并随数据复制。示例通过初始化服务部署，修改代码后需要重新运行初始化服务。函数执行期间会阻塞 Redis 处理其他命令，因此应保持短小；生产部署还需规划函数版本、权限和回滚。

本示例面向单机 Redis：它把前缀作为 `keys[1]`，再在 Lua 中动态生成实际桶键。Redis 函数访问的键应显式作为键参数传入；用于 Cluster 时需要重新设计键和路由，并确保相关键位于同一个哈希槽。Redis 故障时的超时、放行或拒绝策略也需要由应用明确决定。

## 输出与实验

每行输出中的 `request` 是本次循环编号，`allowed` 是判断结果，`current` 和 `previous` 是两个桶的计数，`previousWeight` 是上一桶权重。运行开始时可能已经存在前一次运行留下的桶；请求也可能跨越桶边界，所以每次输出不一定相同。等待已有桶过期后再运行可以重新观察。
