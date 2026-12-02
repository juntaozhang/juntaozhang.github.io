package com.spark.monitor.example;

import org.apache.spark.SparkConf;
import org.apache.spark.api.java.JavaPairRDD;
import org.apache.spark.api.java.JavaRDD;
import org.apache.spark.api.java.JavaSparkContext;
import scala.Tuple2;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 端到端验证作业: 覆盖多 Job / 多 Stage / Shuffle / 倾斜 / Spill 场景。
 *
 * <p>Listener 不在代码里注册，完全通过 --conf spark.extraListeners 注入，
 * 以此验证对业务代码的零侵入性。</p>
 */
public class MonitorExampleJob {

    public static void main(String[] args) {
        SparkConf conf = new SparkConf().setAppName("spark-kafka-listener-e2e");
        try (JavaSparkContext sc = new JavaSparkContext(conf)) {
            Random rnd = new Random(7);

            // ---- Job 1: 倾斜 key 的 reduceByKey，制造 ShuffleWrite/Read ----
            List<Tuple2<String, Integer>> data = new ArrayList<>(2_000_000);
            for (int i = 0; i < 2_000_000; i++) {
                String key = rnd.nextInt(100) < 60 ? "skew-key" : "key-" + rnd.nextInt(20);
                data.add(new Tuple2<>(key, rnd.nextInt(1000)));
            }
            JavaPairRDD<String, Integer> pairs = sc.parallelizePairs(data, 8);
            JavaPairRDD<String, Integer> counts = pairs.reduceByKey(Integer::sum).cache();
            System.out.println("[e2e] job1 distinct keys = " + counts.count());

            // ---- Job 2: join 触发第二轮 Shuffle，产生多 Stage 流水线 ----
            JavaPairRDD<String, Tuple2<Integer, Integer>> joined =
                    counts.join(pairs.repartition(4));
            System.out.println("[e2e] job2 joined rows = " + joined.count());

            // ---- Job 3: 大分区排序，强制 spill，验证内存/溢写指标 ----
            List<Tuple2<Integer, Integer>> big = new ArrayList<>(5_000_000);
            for (int i = 0; i < 5_000_000; i++) {
                big.add(new Tuple2<>(rnd.nextInt(1_000_000), i));
            }
            JavaPairRDD<Integer, Integer> sorted =
                    sc.parallelizePairs(big, 6).sortByKey().coalesce(2);
            System.out.println("[e2e] job3 first = " + sorted.take(2));

            // ---- Job 4: 简单 count，验证短任务也有完整事件 ----
            List<Integer> simple = new ArrayList<>(100_000);
            for (int i = 1; i <= 100_000; i++) {
                simple.add(i);
            }
            System.out.println("[e2e] job4 count = " + sc.parallelize(simple, 4).count());

            System.out.println("[e2e] all jobs finished");
        }
    }
}
