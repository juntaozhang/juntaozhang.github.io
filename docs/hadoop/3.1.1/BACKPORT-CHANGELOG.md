# Changelog

## 20260908 Yarn

| JIRA      | CHERRY PICK FROM | 作用                                  |
|-----------|------------------|---------------------------------------|
| YARN-8629 | 450c791ecf5      | 修复容器清理时删除 Cgroups 失败的问题 |

## 20260910 HDFS RPC 相关优化

| JIRA         | CHERRY PICK FROM | 备注                                                     |
|--------------|------------------|----------------------------------------------------------|
| HDFS-13658   | c0ac0a53370      | 暴露 HighestPriorityLowRedundancy 统计，便于监控重建队列 |
| HDFS-13831   | 2cbc3c7d43c      | 将 block 批量删除增量改为可配置                          |
| HDFS-13051   | 2dd27c999b2      | 修复 edit queue 写满时异步 editlog rolling 死锁          |
| HADOOP-16307 | cf0d5a0e6ee      | 对 FileStatus 的 user/group 名做 intern，降低内存占用    |
| HADOOP-16248 | 55cc35c0e14      | 修复高负载下 MutableQuantiles 内存泄漏                   |
| HDFS-13977   | 9dc921f5e5d      | QJM 输出流覆写 shouldForceSync，修正自动 sync 行为       |
| HDFS-14523   | 41c0757a1f5      | 移除 NetworkTopology 多余读锁，降低 NN 锁竞争            |
| HDFS-15622   | 7a3085d552c      | 迭代重建队列时清理已删除块，避免其滞留并反复占用调度预算 |

## 20260914 HDFS-15553 实现

| JIRA       | CHERRY PICK FROM | 备注                                                                |
|------------|------------------|---------------------------------------------------------------------|
| HDFS-15553 | in-house         | 引入 ReadWriteRpcCallQueue，读 RPC 批量合并以提升 NameNode RPC 吞吐 |
| HDFS-13578 | a109f2b32f0      | ClientProtocol 方法加 ReadOnly 注解（SBN 读优化）                   |

## 20260919 原生编译修复

| JIRA         | CHERRY PICK FROM | 作用                                                       |
|--------------|------------------|------------------------------------------------------------|
| HADOOP-17569 | 2717203f858f     | 修复 Fedora 33 下原生（native）代码编译失败的问题（#2886） |

## 20261014 Yarn Queue

| JIRA       | CHERRY PICK FROM | 作用                                                                                                                                                         |
|------------|------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------|
| YARN-11828 | in-house         | 新增 `yarn.scheduler.capacity.non-exclusive-label.queue-limit-enable` 配置，开启后非独占分区的 DEFAULT 请求借用会受队列在该 label 上 maximum-capacity 的限制 |
| YARN-11926 | 25e81726c3d      | 修复 `TestRMWebServicesReservation` 因时间戳过期导致的测试失败                                                                                               |

## 20261019 MapReduce

| JIRA           | CHERRY PICK FROM | 作用                                                                                                                       |
|----------------|------------------|----------------------------------------------------------------------------------------------------------------------------|
| MAPREDUCE-7131 | eb0b5a844f96     | 修复 Job History Server 将文件从 intermediate 移到 finished 时的竞态：误判文件仍在 intermediate，导致重复处理 / 状态不一致 |

## 20261031 HDFS 空间记账优化（降低 du/df 磁盘 IO）

将 HDFS used 空间统计从 `du`/`df` 改为基于内存 replica 映射计算，并重修并发安全问题。

| JIRA       | CHERRY PICK FROM | 作用                                                                                                                                                           |
|------------|------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------|
| HDFS-14313 | 3aea2bcf120      | 基线主功能：从 `FsDatasetImpl#volumeMap` 内存副本计算 hdfs used，替代 `df`/`du`（已在 HEAD）                                                                   |
| HDFS-14986 | f1a19b7a3f5      | 修复并发遍历 replicaInfos 抛 `ConcurrentModificationException`：`deepCopyReplica` 加 `datasetLock`，并推迟首次刷新出启动路径（对齐 3.1，未采用 3.2 的 revert） |
| HDFS-15039 | 20903f72b40      | 缓存 `FinalizedReplica` 的 meta 文件长度，减少 `getMetadataLength()` 的 `File.length()` 调用                                                                   |
| HDFS-15174 | 268e35d3ae7      | `refresh()` 改用内存 `getBytesOnDisk()` 替代 `getBlockDataLength()`（stat block 文件），进一步降低磁盘 IO                                                      |

> 生效前提：需在 `core-site.xml` 配置
>
`fs.getspaceused.classname=org.apache.hadoop.hdfs.server.datanode.fsdataset.impl.ReplicaCachingGetSpaceUsed`
> （默认仍为 `DU`），否则以上优化不生效。

## 20261121 Yarn Container Metrics

| JIRA       | CHERRY PICK FROM | 作用                                                                                                                                                                                                                                                                                      |
|------------|------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| YARN-12065 | in-house         | NM 新增 container 执行时长及完整生命周期平均值；RM 新增生命周期平均值和分位数，支持通过 `yarn.resourcemanager.container.lifecycle.quantile.intervals` 配置滚动统计窗口                                                                                                                    |
| YARN-6966  | 9d3c39e9dd8      | 修复 NM 重启后 container 指标可能出现负数的问题                                                                                                                                                                                                                                           |
| YARN-10455 | 3a360b4bf13      | 修复 `TestNMProxy.testNMProxyRPCRetry` 不稳定：dummy 地址改为 `127.0.0.1:1` 保证快速连接失败，并用 `LambdaTestUtils.intercept` 断言 `SocketException`，避免 RPC 重试拖到超时                                                                                                              |
| YARN-8672  | cba0bbe98c1      | 修复 `TestContainerManager#testLocalingResourceWhileContainerRunning` 偶发超时：localization token 文件名加入时间戳保证唯一，并显式透传给 localizer，避免二次 localize / NM 重启时读到残留旧 token 卡住。冲突处按本分支保留（分支无 `testDiskCheckFailure` 方法），生产代码改动与上游一致 |
| YARN-7387  | a110024fcc9      | 修复 `TestIncreaseAllocationExpirer` 偶发失败：`am1.allocate()` 后补充 `rm1.drainEvents()` 再断言，等待异步事件处理完成（改动与上游逐字节一致）                                                                                                                                           |
| YARN-9325  | d242b166ed9      | 修复 `TestQueueManagementDynamicEditPolicy` 偶发失败：`Float.compare` 改为 `Math.abs(...)` 正确按误差阈值比较浮点容量（改动与上游逐字节一致）                                                                                                                                             |

NM 新增指标：

```text
ContainerExecutionDurationNumOps
ContainerExecutionDurationAvgTime
ContainerLifecycleNumOps
ContainerLifecycleAvgTime
```

RM 新增平均值指标（RM 分配到处理完成）：

```text
ContainerLifecycleNumOps
ContainerLifecycleAvgTime
```

RM 默认在 `60s`、`300s`、`3600s` 三个滚动窗口分别新增以下分位数指标：

```text
ContainerLifecycle60sNumOps
ContainerLifecycle60s50thPercentileMillis
ContainerLifecycle60s75thPercentileMillis
ContainerLifecycle60s90thPercentileMillis
ContainerLifecycle60s95thPercentileMillis
ContainerLifecycle60s99thPercentileMillis

ContainerLifecycle300sNumOps
ContainerLifecycle300s50thPercentileMillis
ContainerLifecycle300s75thPercentileMillis
ContainerLifecycle300s90thPercentileMillis
ContainerLifecycle300s95thPercentileMillis
ContainerLifecycle300s99thPercentileMillis

ContainerLifecycle3600sNumOps
ContainerLifecycle3600s50thPercentileMillis
ContainerLifecycle3600s75thPercentileMillis
ContainerLifecycle3600s90thPercentileMillis
ContainerLifecycle3600s95thPercentileMillis
ContainerLifecycle3600s99thPercentileMillis
```

## 20261205 HDFS DataNode 读长尾修复

| JIRA       | CHERRY PICK FROM | 作用                                                                                             |
|------------|------------------|--------------------------------------------------------------------------------------------------|
| HDFS-13359 | f2007818fc9      | `FsDatasetImpl#getBlockInputStream` 去掉 `synchronized(this)`，改用 `datasetLock`，降低读路径锁竞争 |
| HDFS-13671 | 56d249759fc      | **仅 DN 部分**：`ReplicaMap` 从 `FoldedTreeSet` 改为 `LightWeightResizableGSet`，避免长期增删后树失衡导致读退化 |
| HDFS-18055 | in-house         | 修复 `ProvidedVolumeImpl` 双 GSet 共享导致 `volumeMap` 桶链断裂的问题 |

详细分析见 [HDFS DataNode 读长尾故障分析与修复报告](/hadoop/3.1.1/HDFS-13671-DN.html)。

## 20261213 HDFS 受保护目录

`fs.protected.directories` 原本只在 delete 路径拦截；回收站开启时 `hdfs dfs -rm` 走 rename 到 `.Trash` 即可绕过。

| JIRA       | CHERRY PICK FROM | 作用                                                                                                                                                                       |
|------------|------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| HDFS-14802 | 67f2c491fe3      | 保护从 delete 扩展到 rename：`checkProtectedDescendants` 由 `FSDirDeleteOp` 抽到 `DFSUtil` 供 delete/rename 共用，旧 rename RPC 入口（私有 `renameTo`）接入检查；`FSDirectory#getProtectedDirectories`、`isNonEmptyDirectory` 改 public |
| HDFS-15243 | 0fe49036e55      | 新增开关 `dfs.protected.subdirectories.enable`（默认 false）；开启后 `checkProtectedDescendants` 向上回溯祖先路径，受保护目录的任意子目录 delete/rename 也被拦截             |
| HDFS-15540 | 2ffe00fc46a      | 堵回收站绕过：rename2 公共 `renameTo`（`TO_TRASH` 选项走此入口）在路径解析后立即检查，阻止受保护非空目录被移入 `.Trash` 等效删除                                             |

