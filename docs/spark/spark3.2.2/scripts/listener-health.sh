#!/usr/bin/env bash
# ============================================================
# KafkaSparkListener 健康诊断：一条命令判断 listener 是否正常工作
#
# 用法:
#   ./scripts/listener-health.sh                      # 全量检查（Kafka + Pushgateway + Prometheus）
#   ./scripts/listener-health.sh <appId>              # 只看某个应用
#   TOPIC=spark-metrics-events PG=http://localhost:9091 PROM=http://localhost:9090 ./scripts/listener-health.sh
#
# 退出码: 0=健康  1=发现异常  2=依赖不可达
# ============================================================
set -uo pipefail

KAFKA_CONTAINER="${KAFKA_CONTAINER:-spark-monitor-kafka}"
TOPIC="${TOPIC:-spark-metrics-events}"
PG="${PG:-http://localhost:9091}"
PROM="${PROM:-http://localhost:9090}"
APP_FILTER="${1:-}"
WINDOW_SEC="${WINDOW_SEC:-30}"          # 消费心跳的回溯窗口（秒）
STALE_SEC="${STALE_SEC:-180}"           # 心跳/推送超过该秒数视为不新鲜
EXIT_CODE=0

red()   { printf "\033[31m%s\033[0m\n" "$*"; }
grn()   { printf "\033[32m%s\033[0m\n" "$*"; }
ylw()   { printf "\033[33m%s\033[0m\n" "$*"; }

echo "############ 1/3 Kafka 心跳（dead-man's switch，最可靠）############"
# 从最新消息里取最近 WINDOW_SEC 秒的 heartbeat（按 appId 取最后一条）
RAW=$(timeout $((WINDOW_SEC + 10)) docker exec "$KAFKA_CONTAINER" \
  /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic "$TOPIC" \
  --from-beginning --timeout-ms $((WINDOW_SEC * 1000)) 2>/dev/null \
  | grep '"eventType":"heartbeat"' | tail -50)

if [ -z "$RAW" ]; then
  ylw "未抓到 heartbeat：可能 (a) 当前无作业运行 (b) 作业刚启动未满一个心跳周期 (c) listener 没生效"
else
  NOW_MS=$(date +%s%3N)
  echo "$RAW" | python3 -c "
import json,sys
now=int('$NOW_MS'); stale=int('$STALE_SEC')*1000; flt='$APP_FILTER'
seen={}
for line in sys.stdin:
    try: e=json.loads(line)
    except: continue
    app=e.get('appId','?')
    if flt and app!=flt: continue
    seen[app]=(e['timestamp'], e.get('payload',{}).get('listenerHealth',{}))
if not seen:
    print('  (没有匹配 appId=%s 的心跳)' % flt); sys.exit(2)
for app,(ts,h) in seen.items():
    age=(now-ts)/1000
    ok = (age*1000 < stale) and (not h.get('disabled')) and (h.get('eventsSendFailed',0)==0) \
         and (h.get('eventsDropped',0)==0) and (h.get('eventsAbandonedOnShutdown',0)==0)
    flag='OK ' if ok else 'BAD'
    print('  [%s] app=%s 心跳年龄=%.0fs sentOk=%s failed=%s dropped=%s abandoned=%s errCount=%s disabled=%s sinceLastOk=%sms' % (
        flag, app, age, h.get('eventsSentOk'), h.get('eventsSendFailed'), h.get('eventsDropped'),
        h.get('eventsAbandonedOnShutdown'), h.get('monitorErrorCount'), h.get('disabled'),
        h.get('millisSinceLastSuccessSend')))
    sys.exit(0 if ok else 1)
" || EXIT_CODE=1
fi

echo
echo "############ 2/3 Pushgateway（自监控 gauge，按 instance=appId 分组）############"
if curl -sf --max-time 4 "$PG/-/healthy" >/dev/null 2>&1; then
  NOW=$(date +%s)
  curl -s --max-time 5 "$PG/metrics" | python3 -c "
import sys,re
now=int('$NOW'); stale=int('$STALE_SEC'); flt='$APP_FILTER'
pt={}; fail={}; disabled={}; sentok={}
for line in sys.stdin:
    if line.startswith('#'): continue
    m=re.match(r'(\w+)\{([^}]*)\}\s+([\d.eE+-]+)', line)
    if not m: continue
    name, labels, val = m.groups()
    inst=re.search(r'instance=\"([^\"]+)\"', labels)
    inst=inst.group(1) if inst else '?'
    if flt and inst!=flt: continue
    if name=='push_time_seconds': pt[inst]=float(val)
    elif name=='push_failure_time_seconds': fail[inst]=float(val)
    elif name=='spark_kafka_listener_disabled': disabled[inst]=int(float(val))
    elif name=='spark_kafka_listener_events_sent_ok_total': sentok[inst]=float(val)
if not pt:
    print('  Pushgateway 无分组（未配置 pushgateway.url 或还没推送过）')
else:
    for inst,t in sorted(pt.items()):
        age=now-int(t)
        status='OK ' if age<stale and fail.get(inst,0)==0 and disabled.get(inst,0)==0 else 'STALE/ERR'
        print('  [%s] app=%s 最后推送=%ss前 sentOk=%s pushFail=%s disabled=%s' % (
            status, inst, age, int(sentok.get(inst,0)), fail.get(inst,0), disabled.get(inst,0)))
"
else
  ylw "Pushgateway 不可达（$PG）——若未启用该通道可忽略，Kafka 心跳仍可独立判活"
fi

echo
echo "############ 3/3 Prometheus（PromQL，适合接告警）############"
if curl -sf --max-time 4 "$PROM/-/ready" >/dev/null 2>&1; then
  for q in \
    "spark_kafka_listener_events_send_failed_total > 0" \
    "spark_kafka_listener_disabled == 1" \
    "spark_kafka_listener_events_dropped_total > 0" \
    "spark_kafka_listener_events_abandoned_on_shutdown_total > 0"; do
    R=$(curl -s --get "$PROM/api/v1/query" --data-urlencode "query=$q" \
        | python3 -c "import json,sys;print(len(json.load(sys.stdin)['data']['result']))" 2>/dev/null)
    [ "${R:-0}" != "0" ] && { red "  触发: $q (${R} 个序列)"; EXIT_CODE=1; } || grn "  正常: $q"
  done
else
  ylw "Prometheus 不可达（$PROM）——未启用监控栈时可忽略"
fi

echo
if [ "$EXIT_CODE" = "0" ]; then grn "==> 诊断结论: 未发现异常"; else red "==> 诊断结论: 发现异常，见上方 BAD/STALE/触发项"; fi
exit $EXIT_CODE
