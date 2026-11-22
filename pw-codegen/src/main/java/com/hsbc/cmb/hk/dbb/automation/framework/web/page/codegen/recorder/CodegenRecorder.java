package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.recorder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 操作序列录制器（独立于注入脚本，Java 侧保序）。
 *
 * <p>被测页 recorder 回传真实用户操作（click / fill / check），每项经 {@link #record} 写入一条带全局递增序号的
 * {@link Action}。<b>字段键（fieldKey = 拾取条目的 sigKey）</b>由调用方在匹配到已拾取元素后传入，
 * 未匹配到拾取元素（如点击了未拾取的页面区域）的操作被忽略（不污染产物）。
 * O7：同一字段键后写覆盖前写（用户逐键输入只保留终值），首次出现顺序单独保序。
 *
 * <p>{@link #orderedFieldKeys()} 返回<b>首次出现顺序去重</b>的字段键序列，供 {@code CodegenLauncher}
 * 重排 entries，使生成的 Step / Assert 方法体按用户真实操作先后排列（而非按拾取顺序）。
 */
public final class CodegenRecorder {

    /**
     * O7：同一字段只保留末次动作。输入事件逐键触发时，下游只关心终值（fillValuesFromRecorder）
     * 和首次出现序（字段排序），不需要保留每键一条的完整历史。
     */
    private final Map<String, Action> lastByKey = new LinkedHashMap<>();
    private final Set<String> firstOrder = new LinkedHashSet<>();
    private final AtomicLong seq = new AtomicLong();

    /** 一条录制动作（fieldKey + 动作类型 + 输入值 + 全局序号）。 */
    public static final class Action {
        public final String fieldKey;
        public final String type;
        public final String value;
        public final long seq;

        public Action(String fieldKey, String type, String value, long seq) {
            this.fieldKey = fieldKey;
            this.type = type;
            this.value = value;
            this.seq = seq;
        }
    }

    /**
     * 记录一条动作；fieldKey 为空（未匹配到拾取元素）时忽略。同键后写覆盖，首现序不变。
     *
     * <p>R5-05：写入来自消息派发线程与引擎线程，读取来自 regeneration 线程，必须整体同步；
     * 仅用 {@link AtomicLong} 保序号并不能保护两个 LinkedHash* 的结构一致性。
     */
    public synchronized void record(String fieldKey, String type, String value) {
        recordAndReportFirst(fieldKey, type, value);
    }

    /**
     * 原子地记录动作并回报该字段是否<b>首次</b>出现。
     *
     * <p>R5-14：替代调用方「orderedFieldKeys().contains(key) → record(key)」的两步写法，
     * 后者每次都整体复制集合，N 个动作整体 O(N²)，且两步之间可能被另一线程插入。
     */
    public synchronized boolean recordAndReportFirst(String fieldKey, String type, String value) {
        if (fieldKey == null || fieldKey.isBlank()) return false;
        boolean first = firstOrder.add(fieldKey);
        lastByKey.put(fieldKey, new Action(fieldKey, type, value, seq.incrementAndGet()));
        return first;
    }

    /** 每个字段的末次动作快照（下标 = 字段首次出现顺序）。 */
    public synchronized List<Action> snapshot() {
        return new ArrayList<>(lastByKey.values());
    }

    /** 首次出现顺序去重后的字段键序列（驱动 entries 重排）。 */
    public synchronized List<String> orderedFieldKeys() {
        return new ArrayList<>(firstOrder);
    }

    /** O(1) 判断字段是否已出现，不再复制整个集合。 */
    public synchronized boolean contains(String fieldKey) {
        return fieldKey != null && firstOrder.contains(fieldKey);
    }

    public synchronized boolean isEmpty() {
        return lastByKey.isEmpty();
    }
}
