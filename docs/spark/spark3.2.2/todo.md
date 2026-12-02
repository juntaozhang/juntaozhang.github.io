# spark-kafka-listener 待办清单（TODO）

> 快照：2026-12-02 11:11；范围仅限 spark-kafka-listener 模块
> 基线：`mvn -o test` 28 个用例全绿；已修复项不在此表（按约定直接删除）
> 原则：只 review 报告、不主动改代码

---

## 🟢 微瑕疵（3 项，可修可不修）

### 1. abort() 对 KafkaEventSink 的向下转型耦合

- [ ] `AsyncSinkDispatcher.abort()`（:235-238）用 `instanceof KafkaEventSink` 向下转型调
  `closeFast()`，dispatcher 对具体实现产生耦合（此前用 `ErrorEventEnqueuer` 接口解过
  sink↔dispatcher 循环依赖，此处风格不一致）
- 建议：把 `closeFast()` 提为 `EventSink` 接口方法（或默认方法委托 `close()`），
  abort() 直接调接口，去掉 instanceof

### 2. MonitorConf 内联重复取 Logger

- [ ] `getTaskDurationQuantiles()` 内 3 处 `LoggerFactory.getLogger(MonitorConf.class)`
  可提为一个静态常量字段（slf4j 有缓存，开销可忽略，纯风格问题）

### 3. close() 兼容签名的超时口径不一致

- [ ] `AsyncSinkDispatcher.close()`（:207-208）无参兼容版仍用 `close(60_000L)`，
  与新默认 drain 15s 不一致；调用点实际都走带参版本，仅口径不齐
- 建议：改为 `close(monitorConf 默认 15s)` 或注释说明 60s 仅兜底
