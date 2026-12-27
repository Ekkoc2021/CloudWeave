# Java 调用方如何平稳提交任务

复制 `SubmissionBudget.java` 即可在 Java 17 以上使用。它只控制单个进程内的提交节奏和并发，未引入 SDK、重试库或项目密钥。服务端仍负责最终准入、审计和计费。

## 分配预算

一个项目允许每秒 100 次、每分钟 3000 次，长期发送上界是每秒 50 次。若只有一个进程，预留 10% 给突发变化，取 45 次/秒。两个进程均分时可各取 fraction=0.45。最大同时在途数和等待数也要分别分配。实例数动态变化时使用网关统一调度或更新份额，不允许每个实例都拿到完整预算。

```java
// 每个项目与调用方共用一个实例，不要在处理每个请求时重建。
var budget = new SubmissionBudget(100, 3000, 0.90, 8, 16);
var http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();
```

调用边界示意，具体鉴权、请求和事件解析按 [HTTP 契约](../../docs/agent-runtime.openapi.json) 实现。

```java
try (var permit = budget.acquire(Duration.ofMillis(250))) {
    var run = submitOnce(http, idempotencyKey, input);
    followEvents(http, run.runId(), lastSeenEventId);
    return readAndVerify(http, run.runId());
}
```

- 许可覆盖提交、SSE 与最终读取。异步版本应在最终完成回调中释放。事件流中断时按编号恢复或查询当前运行，避免重发任务。
- 传入的时限只约束准入等待。应用需从端到端截止时间里扣除等待，再给各次 HTTP 调用设置剩余超时。捕获 InterruptedException 时保持取消语义。同步等待在工作线程执行，避免阻塞事件循环。
- 队列满或剩余时间不足会抛出 TimeoutException，此时尚未发出请求。提交后如果状态不明，按原幂等键和原请求查证，不能用新键把同一操作重新发一遍。调用方超时也不代表服务端任务已结束。
- JVM 暂停后不补发积压的速率额度。许可约束本地开始时刻，网络和线程调度仍可能造成实际到达时间聚集。遇到 429 记录原因并调整负载，保留服务端拒绝能力。
- 多条 SSE 可能长时间占用连接。复用 HttpClient 不等于保证只有 8 条 TCP 连接。流式响应在正常结束、取消与异常时都要关闭。

## 验证

从仓库根目录执行下列命令。测试仅连接随机端口的本机回环服务，不依赖平台和模型。

```sh
javac -encoding UTF-8 --release 17 -d server/target/traffic integrations/traffic/SubmissionBudget.java integrations/traffic/SubmissionBudgetCheck.java
java -cp server/target/traffic io.cloudweave.example.SubmissionBudgetCheck
```

回环测试验证 90 次请求、最短总时长、连接复用、并发、超时、中断和许可释放。平台端吞吐数据来自独立的 Python 探针，两者共用限速思路，不能混用测试数字。
