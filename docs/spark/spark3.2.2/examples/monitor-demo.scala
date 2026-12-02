// ============================================================
// 监控演示作业: 制造多 Job / 多 Stage / Shuffle / Spill 的典型负载
// 运行: spark-shell --master local[4] -i examples/monitor-demo.scala
//   （extraListeners 等参数见 scripts/run-demo.sh）
// ============================================================
import scala.util.Random

val sc = spark.sparkContext
sc.setLocalProperty("callSite.short", "spark-kafka-listener-demo")

// 1) 构造倾斜数据: key-0 占 60%，制造明显的长尾与 shuffle read 倾斜
// 注意 Scala 2.12 的整数字面量不支持下划线分隔，range 用 `1 to N`（to 两侧需空格）
val rnd = new Random(42)
val rdd = sc.parallelize(1 to 2000000, 8).map { _ =>
  val key = if (rnd.nextInt(100) < 60) "key-0" else s"key-${rnd.nextInt(20)}"
  (key, rnd.nextInt(1000))
}

// 2) 第一个 Job: reduceByKey 产生 Shuffle（ShuffleWrite + ShuffleRead）
val wordCounts = rdd.reduceByKey(_ + _).cache()
println(s"[demo] distinct keys = ${wordCounts.count()}")

// 3) 第二个 Job: join 再制造一次 Shuffle，触发多 Stage 流水线
val duplicated = rdd.map { case (k, v) => (k, v.toLong) }
val joined = wordCounts.join(duplicated.repartition(4))
println(s"[demo] joined rows = ${joined.count()}")

// 4) 第三个 Job: 大分区 sortBy 强制内存不足时 spill，验证 spill/内存指标
val big = sc.parallelize(1 to 5000000, 6).map(x => (rnd.nextInt(), x))
println(s"[demo] sorted sample = ${big.sortByKey().take(3).mkString(",")}")

// 5) 触发一个失败 Job（除零），验证 JOB_END failed 事件（可选，默认注释）
// val failed = sc.parallelize(1 to 10).map(100 / _).count()

println("[demo] all jobs finished, check Kafka topic spark-metrics-events")
// 以 -i 方式运行时读到文件末尾(EOF) spark-shell 会自动退出，无需 :quit
