package com.change.rag;

import java.util.List;

/**
 * 一次混合检索的结果。
 *
 * @param hits     命中列表，按相关度从高到低；没有命中时是空列表（不是 null）
 * @param tookMs   耗时（毫秒）。优先取 ES 响应里的 {@code took}（原生 RRF / 纯 BM25 取那一次
 *                 查询的 took；回退路径取 BM25 与 kNN 两次查询 took 之和）；ES 没有返回
 *                 took 时退回实际墙钟耗时
 * @param degraded 是否降级：true 表示查询向量不可用、本次只跑了 BM25 一路（结果仍可用，
 *                 但召回率会下降，前端/调用方应提示「仅关键词检索」）。ES 不支持原生 RRF
 *                 而走应用侧两路 RRF 回退<b>不算</b> degraded——两路都跑了，结果质量不降
 */
public record SearchResult(List<SearchHit> hits, long tookMs, boolean degraded) {
}
