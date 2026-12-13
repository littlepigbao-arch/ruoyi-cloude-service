package com.ruoyi.ai.agent.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.ruoyi.ai.agent.AgentTools;
import com.ruoyi.ai.agent.WriteManifest;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * Deterministic read-only workbook query kernel (Q01-Q06, 2026-12-03 任务书阶段 1).
 *
 * <p>数据来源是服务端可信工作簿快照（与 WriteManifest/AgentTools 完全相同的 snapshot JSON），
 * 全量扫描 snapshot 里真实存在的 cellData，不依赖 scanRows=5000、values 预览、界面 usedRange
 * 或 Sheet 声明容量。查询是纯函数：不写 snapshot、不写草稿、不改行隐藏/筛选资源。</p>
 *
 * <p>契约（详见 .tmp-c5-evidence/20261203-query-plan-fix/03-kernel-design.md）：
 * <ul>
 *   <li>条件：equals / in / contains（字符串，显式声明才做包含）与 gt / gte / lt / lte / eq（十进制数值比较）；</li>
 *   <li>组合：有界 and/or（最多 2 层、8 个叶子），不执行任何模型生成的 SQL/JS/表达式；</li>
 *   <li>匹配：默认整串精确，保留前导零、连字符、大小写与原值，不做类型转换；</li>
 *   <li>返回：每命中含 sheetId、sheetName、1-based 行号、A1 地址、命中值、所需列值，另有命中总数、
 *       已返回数、条件、来源版本/摘要、complete 标记与稳定 cursor；</li>
 *   <li>失败语义：预算/超时/来源不可读返回 INCOMPLETE + reason，绝不当作"无匹配"。</li>
 * </ul>
 *
 * <p>本类不写数据库、不新增持久化：分页 cursor 只编码查询指纹、来源版本/摘要和已返回偏移。</p>
 */
public final class WorkbookQueryService {
    public static final int MAX_SHEETS = 200;
    public static final int MAX_PAGE_SIZE = 100;
    public static final int MAX_IN_VALUES = 100;
    public static final int MAX_CONDITION_LEAVES = 8;
    public static final int MAX_CONDITION_DEPTH = 2;
    public static final int MAX_RETURN_COLUMNS = 20;
    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final long DEFAULT_MAX_CELLS = 2_000_000L;
    public static final long DEFAULT_MAX_MILLIS = 3_000L;

    public static final Set<String> STRING_OPS = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList("equals", "in", "contains")));
    public static final Set<String> NUMERIC_OPS = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList("gt", "gte", "lt", "lte", "eq")));

    /**
     * 快照兜底裁剪标记（阶段 2A 决策三）：前端在用 {@code manualSnapshot()} 兜底时必须在快照顶层写入
     * {@code "snapshotTruncated": true}，可附带 {@code "snapshotTruncatedReason": "..."}。
     * 内核一旦识别到该标记，任何查询都不得返回 COMPLETE（无法保证全量）。
     */
    public static final String SNAPSHOT_TRUNCATED_FIELD = "snapshotTruncated";
    public static final String SNAPSHOT_TRUNCATED_REASON_FIELD = "snapshotTruncatedReason";

    private static final Set<String> SPEC_FIELDS = Collections.unmodifiableSet(new LinkedHashSet<>(
        Arrays.asList("sheetIds", "headerRow", "caseSensitive", "trim", "where", "returnColumns", "pageSize", "cursor")));
    private static final Set<String> COLUMN_FIELDS = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList("letter", "index", "name")));
    private static final Set<String> LEAF_FIELDS = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList("column", "op", "values")));

    /** 扫描预算。maxMillis=0 表示立即返回超时（用于确定性测试）。 */
    public static final class Budget {
        final long maxCells;
        final long maxMillis;

        public Budget() {
            this(DEFAULT_MAX_CELLS, DEFAULT_MAX_MILLIS);
        }

        public Budget(long maxCells, long maxMillis) {
            this.maxCells = maxCells;
            this.maxMillis = maxMillis;
        }
    }

    private WorkbookQueryService() {
    }

    public static void validateDistinctSource(JsonNode snapshot, JsonNode args) {
        distinctColumn(snapshot, args);
    }

    public static int countDistinct(JsonNode snapshot, JsonNode args, Budget budget) {
        long start = System.nanoTime();
        require(!snapshot.path(SNAPSHOT_TRUNCATED_FIELD).asBoolean(false),
            "SOURCE_TRUNCATED: 无法在裁剪后的快照上统计全部不同值");
        int column = distinctColumn(snapshot, args);
        int headerRow = readHeaderRow(args);
        JsonNode cellData = AgentTools.sheet(snapshot, text(args, "sheetId")).path("cellData");
        require(cellData.isObject(), "SOURCE_UNREADABLE: Sheet 缺少可信 cellData");
        require(budget.maxCells > 0, "QUERY_BUDGET_EXCEEDED: 去重计数扫描预算为 0");
        require(budget.maxMillis > 0, "QUERY_TIMEOUT: 去重计数时间预算为 0");

        Set<JsonNode> values = new HashSet<>();
        Iterator<Map.Entry<String, JsonNode>> rows = cellData.fields();
        long scanned = 0;
        while (rows.hasNext()) {
            require(++scanned <= budget.maxCells, "QUERY_BUDGET_EXCEEDED: 去重计数超过扫描预算");
            require(System.nanoTime() - start < budget.maxMillis * 1_000_000L, "QUERY_TIMEOUT: 去重计数超过时间预算");
            Map.Entry<String, JsonNode> entry = rows.next();
            if (parseIndex(entry.getKey(), "cellData") < headerRow) {
                continue;
            }
            JsonNode row = entry.getValue();
            require(row.isObject(), "SOURCE_UNREADABLE: 行结构无效");
            JsonNode cell = row.path(Integer.toString(column));
            JsonNode value = cell.path("v");
            if (value.isMissingNode() || value.isNull()) {
                require(!cell.hasNonNull("f") && !cell.hasNonNull("p"), "SOURCE_UNREADABLE: 单元格缺少可用值");
                continue;
            }
            require(value.isTextual() || value.isNumber() || value.isBoolean(), "SOURCE_UNREADABLE: 单元格值类型无效");
            if (!value.isTextual() || !value.asText().trim().isEmpty()) {
                values.add(value.isNumber() ? DecimalNode.valueOf(value.decimalValue().stripTrailingZeros()) : value);
            }
        }
        return values.size();
    }

    private static int distinctColumn(JsonNode snapshot, JsonNode args) {
        String sheetId = text(args, "sheetId");
        String name = text(args, "columnName");
        JsonNode sheet = AgentTools.sheet(snapshot, sheetId);
        Integer column = resolveColumn(ColumnRef.name(name), sheet, readHeaderRow(args));
        require(column != null, "QUERY_COLUMN_NOT_FOUND: Sheet " + sheetId + " 缺少列 " + name);
        return column;
    }

    public static ObjectNode execute(JsonNode snapshot, JsonNode spec) {
        return execute(snapshot, null, spec, new Budget());
    }

    public static ObjectNode execute(JsonNode snapshot, JsonNode spec, Budget budget) {
        return execute(snapshot, null, spec, budget);
    }

    /**
     * 执行一次有界只读查询。
     *
     * @param snapshot       服务端可信工作簿快照
     * @param sourceRevision 调用方持有的来源版本（null 则退化为快照内容哈希）
     * @param spec           查询契约
     * @param budget         扫描预算
     */
    public static ObjectNode execute(JsonNode snapshot, String sourceRevision, JsonNode spec, Budget budget) {
        long startedNanos = System.nanoTime();
        Budget effectiveBudget = budget == null ? new Budget() : budget;
        ObjectNode out = obj();

        require(snapshot != null && snapshot.isObject(), "QUERY_SPEC_INVALID: 快照必须是对象");
        require(spec != null && spec.isObject(), "QUERY_SPEC_INVALID: 查询条件必须是对象");
        spec.fieldNames().forEachRemaining(field -> {
            if (!SPEC_FIELDS.contains(field)) {
                throw new IllegalArgumentException("QUERY_SPEC_INVALID: 非契约参数 " + field);
            }
        });

        int headerRow = readHeaderRow(spec);
        boolean caseSensitive = readBoolean(spec, "caseSensitive", true);
        boolean trim = readBoolean(spec, "trim", false);
        int pageSize = readPageSize(spec);
        List<ColumnRef> requestedColumns = readReturnColumns(spec.path("returnColumns"));
        Predicate where = readWhere(spec.get("where"));
        List<String> explicitSheets = readSheetIds(spec.path("sheetIds"));
        require(!snapshot.has(SNAPSHOT_TRUNCATED_FIELD) || snapshot.path(SNAPSHOT_TRUNCATED_FIELD).isBoolean(),
            "QUERY_SPEC_INVALID: " + SNAPSHOT_TRUNCATED_FIELD + " 必须为布尔");
        boolean sourceTruncated = snapshot.path(SNAPSHOT_TRUNCATED_FIELD).asBoolean(false);
        String truncatedReason = snapshot.path(SNAPSHOT_TRUNCATED_REASON_FIELD).asText("");

        String revision = sourceRevision == null || sourceRevision.trim().isEmpty() ? hash(snapshot) : sourceRevision;
        String digest = WriteManifest.digest(snapshot);

        ObjectNode queryEcho = (ObjectNode) spec.deepCopy();
        queryEcho.remove("cursor");
        out.set("query", queryEcho);
        ObjectNode source = obj().put("revision", revision).put("digest", digest).put("truncated", sourceTruncated);
        if (sourceTruncated) {
            source.put("truncatedReason", truncatedReason);
        }
        out.set("source", source);
        out.set("rules", obj().put("includeHiddenRows", true).put("includeFilteredRows", true)
            .put("matching", "exact-by-default").put("typeConversion", "none"));

        JsonNode sheetsNode = snapshot.path("sheets");
        if (!sheetsNode.isObject() || sheetsNode.size() == 0) {
            return incomplete(out, "SOURCE_UNREADABLE: 快照缺少 sheets", pageSize, 0);
        }
        if (sheetsNode.size() > MAX_SHEETS) {
            return incomplete(out, "SOURCE_BUDGET_EXCEEDED: 快照包含 " + sheetsNode.size() + " 张 Sheet，超过 " + MAX_SHEETS,
                pageSize, 0);
        }

        String queryFingerprint = WriteManifest.digest(specWithoutPaging(spec));
        int offset = decodeCursor(spec.path("cursor"), queryFingerprint, revision, digest);
        if (effectiveBudget.maxMillis <= 0) {
            return incomplete(out, "QUERY_TIMEOUT: 时间预算为 0", pageSize, offset);
        }
        if (effectiveBudget.maxCells <= 0) {
            return incomplete(out, "QUERY_BUDGET_EXCEEDED: 单元格预算为 0", pageSize, offset);
        }
        long deadlineNanos = startedNanos + effectiveBudget.maxMillis * 1_000_000L;

        List<String> scope = explicitSheets == null ? sheetOrder(snapshot, sheetsNode) : explicitSheets;
        if (explicitSheets != null) {
            for (String id : explicitSheets) {
                if (!sheetsNode.has(id) || !sheetsNode.path(id).isObject()) {
                    return incomplete(out, "SOURCE_UNREADABLE: Sheet 不存在: " + id, pageSize, offset);
                }
            }
        }

        // 解析条件与返回列在每个 Sheet 的实际列号；整本工作簿时允许跳过没有该列的 Sheet。
        List<AppliedSheet> applied = new ArrayList<>();
        List<ObjectNode> coverage = new ArrayList<>();
        for (String sheetId : scope) {
            JsonNode sheet = sheetsNode.path(sheetId);
            JsonNode cellData = sheet.path("cellData");
            if (!cellData.isObject()) {
                return incomplete(out, "SOURCE_UNREADABLE: Sheet " + sheetId + " 缺少可信 cellData", pageSize, offset);
            }
            Map<ColumnRef, Integer> resolved = new LinkedHashMap<>();
            ColumnRef missing = null;
            for (ColumnRef ref : allColumnRefs(where, requestedColumns)) {
                Integer index = resolveColumn(ref, sheet, headerRow);
                if (index == null && missing == null) {
                    missing = ref;
                }
                if (index != null) {
                    resolved.put(ref, index);
                }
            }
            if (missing != null) {
                if (explicitSheets != null) {
                    throw new IllegalArgumentException("QUERY_COLUMN_NOT_FOUND: Sheet " + sheetId + " 缺少列 " + missing.label);
                }
                coverage.add(obj().put("sheetId", sheetId).put("sheetName", sheet.path("name").asText(""))
                    .put("applied", false).put("reason", "COLUMN_NOT_FOUND: " + missing.label));
                continue;
            }
            List<ColumnRef> returnColumns = requestedColumns.isEmpty() ? defaultReturnColumns(where) : requestedColumns;
            applied.add(new AppliedSheet(sheetId, sheet, cellData, resolved, returnColumns));
        }
        if (applied.isEmpty()) {
            throw new IllegalArgumentException("QUERY_COLUMN_NOT_FOUND: 查询范围内没有包含所需列的 Sheet");
        }

        List<JsonNode> hits = new ArrayList<>();
        long matched = 0;
        long scannedCells = 0;
        long scannedRows = 0;
        long formulaCells = 0;
        String incompleteReason = null;

        scan:
        for (AppliedSheet appliedSheet : applied) {
            long sheetCells = 0;
            long sheetRows = 0;
            int firstRow = Integer.MAX_VALUE, firstCol = Integer.MAX_VALUE, lastRow = -1, lastCol = -1;
            ObjectNode sheetCoverage = obj().put("sheetId", appliedSheet.sheetId)
                .put("sheetName", appliedSheet.sheet.path("name").asText(""))
                .put("applied", true)
                .put("declaredRows", appliedSheet.sheet.path("rowCount").asInt(-1))
                .put("declaredColumns", appliedSheet.sheet.path("columnCount").asInt(-1))
                .put("scannedRows", 0L).put("scannedCells", 0L);
            coverage.add(sheetCoverage);
            for (int rowKey : sortedNumericKeys(appliedSheet.cellData)) {
                JsonNode row = appliedSheet.cellData.path(String.valueOf(rowKey));
                if (!row.isObject()) {
                    return incomplete(out, "SOURCE_UNREADABLE: Sheet " + appliedSheet.sheetId + " 行 " + (rowKey + 1) + " 结构无效", pageSize, offset);
                }
                Iterator<Map.Entry<String, JsonNode>> cells = row.fields();
                while (cells.hasNext()) {
                    Map.Entry<String, JsonNode> entry = cells.next();
                    JsonNode cell = entry.getValue();
                    scannedCells++;
                    sheetCells++;
                    int col = parseIndex(entry.getKey(), appliedSheet.sheetId);
                    if (populated(cell)) {
                        firstRow = Math.min(firstRow, rowKey);
                        firstCol = Math.min(firstCol, col);
                        lastRow = Math.max(lastRow, rowKey);
                        lastCol = Math.max(lastCol, col);
                        if (!cell.path("f").asText("").isEmpty()) {
                            formulaCells++;
                        }
                    }
                    if (scannedCells > effectiveBudget.maxCells) {
                        incompleteReason = "QUERY_BUDGET_EXCEEDED: 已扫描 " + scannedCells + " 个单元格，超过预算 "
                            + effectiveBudget.maxCells;
                        sheetCoverage.put("scannedRows", sheetRows).put("scannedCells", sheetCells);
                        sheetCoverage.put("effectiveRange", lastRow < 0 ? "" : a1(firstRow, firstCol) + ":" + a1(lastRow, lastCol));
                        sheetCoverage.set("columns", resolvedColumns(appliedSheet));
                        break scan;
                    }
                    if ((scannedCells & 0x3FF) == 0 && System.nanoTime() >= deadlineNanos) {
                        incompleteReason = "QUERY_TIMEOUT: 已用尽 " + effectiveBudget.maxMillis + "ms 扫描预算";
                        sheetCoverage.put("scannedRows", sheetRows).put("scannedCells", sheetCells);
                        sheetCoverage.put("effectiveRange", lastRow < 0 ? "" : a1(firstRow, firstCol) + ":" + a1(lastRow, lastCol));
                        sheetCoverage.set("columns", resolvedColumns(appliedSheet));
                        break scan;
                    }
                }
                scannedRows++;
                sheetRows++;
                Predicate matchedLeaf = match(where, row, appliedSheet.resolved, caseSensitive, trim);
                if (matchedLeaf != null) {
                    long hitIndex = matched;
                    matched++;
                    if (hitIndex >= offset && hits.size() < pageSize) {
                        hits.add(hit(appliedSheet, row, rowKey, matchedLeaf));
                    }
                }
            }
            sheetCoverage.put("scannedRows", sheetRows).put("scannedCells", sheetCells);
            sheetCoverage.put("effectiveRange", lastRow < 0 ? "" : a1(firstRow, firstCol) + ":" + a1(lastRow, lastCol));
            sheetCoverage.set("columns", resolvedColumns(appliedSheet));
        }

        String finalReason = null;
        if (sourceTruncated) {
            finalReason = "SOURCE_TRUNCATED: 来源快照被裁剪，无法保证全量"
                + (truncatedReason.trim().isEmpty() ? "" : "（" + truncatedReason.trim() + "）");
            if (incompleteReason != null) {
                finalReason = finalReason + "；且 " + incompleteReason;
            }
        } else if (incompleteReason != null) {
            finalReason = incompleteReason;
        }
        boolean complete = finalReason == null;
        out.put("status", complete ? "COMPLETE" : "INCOMPLETE");
        out.put("complete", complete);
        if (complete) {
            out.putNull("reason");
        } else {
            out.put("reason", finalReason);
        }
        out.set("sheets", toArray(coverage));

        long returned = hits.size();
        ObjectNode totals = obj().put("matched", matched).put("returned", returned)
            .put("scannedRows", scannedRows).put("scannedCells", scannedCells)
            .put("pageSize", pageSize).put("offset", offset);
        out.set("totals", totals);
        out.set("hits", toArray(hits));

        String nextCursor = null;
        if (complete && offset + returned < matched) {
            nextCursor = encodeCursor(new Cursor(queryFingerprint, revision, digest, (int) (offset + returned)));
        }
        ObjectNode pages = obj();
        pages.put("pageSize", pageSize);
        pages.put("offset", offset);
        pages.put("returned", returned);
        if (nextCursor == null) {
            pages.putNull("nextCursor");
        } else {
            pages.put("nextCursor", nextCursor);
        }
        out.set("pages", pages);
        ArrayNode warnings = arr();
        if (sourceTruncated) {
            warnings.add("SOURCE_TRUNCATED: 来源快照由前端兜底裁剪生成，查询结果不能当作全量结论");
        }
        if (formulaCells > 0) {
            warnings.add("SHEET_HAS_FORMULAS: " + formulaCells + " 个公式单元格使用快照缓存值，未重新计算");
        }
        out.set("warnings", warnings);
        return out;
    }

    // ---------------------------------------------------------------- query spec

    private static ObjectNode specWithoutPaging(JsonNode spec) {
        ObjectNode copy = (ObjectNode) spec.deepCopy();
        copy.remove("cursor");
        copy.remove("pageSize");
        return copy;
    }

    private static int readHeaderRow(JsonNode spec) {
        if (!spec.has("headerRow")) {
            return 1;
        }
        JsonNode node = spec.path("headerRow");
        require(node.isIntegralNumber() && node.asInt() >= 1 && node.asInt() <= 1_000_000,
            "QUERY_SPEC_INVALID: headerRow 必须为 1-based 正整数");
        return node.asInt();
    }

    private static boolean readBoolean(JsonNode spec, String field, boolean fallback) {
        if (!spec.has(field)) {
            return fallback;
        }
        JsonNode node = spec.path(field);
        require(node.isBoolean(), "QUERY_SPEC_INVALID: " + field + " 必须为布尔");
        return node.booleanValue();
    }

    private static int readPageSize(JsonNode spec) {
        if (!spec.has("pageSize")) {
            return DEFAULT_PAGE_SIZE;
        }
        JsonNode node = spec.path("pageSize");
        require(node.isIntegralNumber() && node.asInt() >= 1 && node.asInt() <= MAX_PAGE_SIZE,
            "QUERY_SPEC_INVALID: pageSize 必须为 1 至 " + MAX_PAGE_SIZE);
        return node.asInt();
    }

    private static List<ColumnRef> readReturnColumns(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return Collections.emptyList();
        }
        require(node.isArray() && node.size() <= MAX_RETURN_COLUMNS,
            "QUERY_SPEC_INVALID: returnColumns 必须为最多 " + MAX_RETURN_COLUMNS + " 项的数组");
        List<ColumnRef> columns = new ArrayList<>();
        for (JsonNode item : node) {
            columns.add(readColumnRef(item, "returnColumns"));
        }
        return columns;
    }

    private static Predicate readWhere(JsonNode node) {
        require(node != null && !node.isMissingNode() && node.isObject(),
            "QUERY_SPEC_INVALID: 缺少 where 查询条件");
        int[] leaves = new int[]{0};
        return readCondition(node, 1, leaves);
    }

    private static Predicate readCondition(JsonNode node, int depth, int[] leaves) {
        require(node.isObject(), "QUERY_SPEC_INVALID: 条件必须是对象");
        boolean and = node.has("and");
        boolean or = node.has("or");
        if (and || or) {
            require(and != or, "QUERY_SPEC_INVALID: and/or 只能出现一个");
            require(depth <= MAX_CONDITION_DEPTH, "QUERY_SPEC_INVALID: 条件嵌套超过 " + MAX_CONDITION_DEPTH + " 层");
            String kind = and ? "and" : "or";
            JsonNode list = node.path(kind);
            require(list.isArray() && list.size() > 0, "QUERY_SPEC_INVALID: and/or 必须为非空数组");
            node.fieldNames().forEachRemaining(field -> {
                if (!kind.equals(field)) {
                    throw new IllegalArgumentException("QUERY_SPEC_INVALID: 条件组只能包含 and 或 or，发现: " + field);
                }
            });
            List<Predicate> children = new ArrayList<>();
            for (JsonNode child : list) {
                children.add(readCondition(child, depth + 1, leaves));
            }
            return Predicate.group(kind, children);
        }
        leaves[0]++;
        require(leaves[0] <= MAX_CONDITION_LEAVES, "QUERY_SPEC_INVALID: 条件数量超过 " + MAX_CONDITION_LEAVES + " 个");
        node.fieldNames().forEachRemaining(field -> {
            if (!LEAF_FIELDS.contains(field)) {
                throw new IllegalArgumentException("QUERY_SPEC_INVALID: 条件字段无效: " + field);
            }
        });
        ColumnRef column = readColumnRef(node.get("column"), "条件列");
        String op = text(node, "op");
        JsonNode rawValues = node.get("values");
        require(rawValues != null && rawValues.isArray() && rawValues.size() > 0,
            "QUERY_SPEC_INVALID: values 必须为非空数组");
        if (STRING_OPS.contains(op)) {
            require("in".equals(op) || rawValues.size() == 1,
                "QUERY_SPEC_INVALID: " + op + " 只接受一个值");
            require(rawValues.size() <= MAX_IN_VALUES, "QUERY_SPEC_INVALID: 条件值数量超过 " + MAX_IN_VALUES);
            List<String> values = new ArrayList<>();
            for (JsonNode value : rawValues) {
                require(value.isTextual() && !value.asText().isEmpty(),
                    "QUERY_SPEC_INVALID: 文本条件值必须是非空字符串");
                values.add(value.asText());
            }
            return Predicate.leaf(column, op, values, null);
        }
        require(NUMERIC_OPS.contains(op), "QUERY_SPEC_INVALID: 未注册运算符 " + op);
        require(rawValues.size() == 1, "QUERY_SPEC_INVALID: 数值条件只接受一个值");
        JsonNode raw = rawValues.get(0);
        require(raw.isNumber() || raw.isTextual(), "QUERY_SPEC_INVALID: 数值条件值必须是数字");
        BigDecimal number;
        try {
            number = new BigDecimal(raw.asText().trim());
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("QUERY_SPEC_INVALID: 数值条件无法解析: " + raw.asText());
        }
        return Predicate.leaf(column, op, null, number);
    }

    private static ColumnRef readColumnRef(JsonNode node, String what) {
        require(node != null && node.isObject(), "QUERY_SPEC_INVALID: " + what + " 必须是对象");
        node.fieldNames().forEachRemaining(field -> {
            if (!COLUMN_FIELDS.contains(field)) {
                throw new IllegalArgumentException("QUERY_SPEC_INVALID: " + what + " 字段无效: " + field);
            }
        });
        int declared = (node.has("letter") ? 1 : 0) + (node.has("index") ? 1 : 0) + (node.has("name") ? 1 : 0);
        require(declared == 1, "QUERY_SPEC_INVALID: " + what + " 必须且只能指定 letter/index/name 之一");
        if (node.has("letter")) {
            require(node.path("letter").isTextual()
                    && node.path("letter").asText().toUpperCase(Locale.ROOT).matches("[A-Z]{1,3}"),
                "QUERY_SPEC_INVALID: " + what + " 的 letter 无效");
            String letter = node.path("letter").asText().toUpperCase(Locale.ROOT);
            return ColumnRef.letter(letter);
        }
        if (node.has("index")) {
            JsonNode index = node.path("index");
            require(index.isIntegralNumber() && index.asInt() >= 0 && index.asInt() < 16_384,
                "QUERY_SPEC_INVALID: " + what + " 的 index 必须为 0-based 列号（0-16383）");
            return ColumnRef.index(index.asInt());
        }
        JsonNode name = node.path("name");
        require(name.isTextual() && !name.asText().trim().isEmpty(),
            "QUERY_SPEC_INVALID: " + what + " 的 name 必须为非空字符串");
        return ColumnRef.name(name.asText());
    }

    private static List<String> readSheetIds(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        require(node.isArray() && node.size() > 0 && node.size() <= MAX_SHEETS,
            "QUERY_SPEC_INVALID: sheetIds 必须为 1 至 " + MAX_SHEETS + " 项数组");
        List<String> ids = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode id : node) {
            require(id.isTextual() && !id.asText().trim().isEmpty(), "QUERY_SPEC_INVALID: sheetId 无效");
            require(seen.add(id.asText()), "QUERY_SPEC_INVALID: sheetId 重复: " + id.asText());
            ids.add(id.asText());
        }
        return ids;
    }

    // ---------------------------------------------------------------- columns

    private static Integer resolveColumn(ColumnRef ref, JsonNode sheet, int headerRow) {
        if (ref.index != null) {
            return ref.index;
        }
        JsonNode header = sheet.path("cellData").path(String.valueOf(headerRow - 1));
        if (!header.isObject()) {
            return null;
        }
        List<Integer> found = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> cells = header.fields();
        while (cells.hasNext()) {
            Map.Entry<String, JsonNode> entry = cells.next();
            JsonNode cell = entry.getValue();
            if (!cell.path("f").asText("").isEmpty() || !cell.path("v").isTextual()) {
                continue;
            }
            if (ref.label.equals(cell.path("v").asText())) {
                found.add(parseIndex(entry.getKey(), sheet.path("id").asText("")));
            }
        }
        if (found.size() > 1) {
            throw new IllegalArgumentException("QUERY_COLUMN_AMBIGUOUS: Sheet " + sheet.path("id").asText("")
                + " 第 " + headerRow + " 行存在重复列名: " + ref.label);
        }
        return found.isEmpty() ? null : found.get(0);
    }

    private static List<ColumnRef> allColumnRefs(Predicate where, List<ColumnRef> requested) {
        Set<ColumnRef> refs = new LinkedHashSet<>();
        collectColumnRefs(where, refs);
        refs.addAll(requested);
        return new ArrayList<>(refs);
    }

    private static List<ColumnRef> defaultReturnColumns(Predicate where) {
        Set<ColumnRef> refs = new LinkedHashSet<>();
        collectColumnRefs(where, refs);
        return new ArrayList<>(refs);
    }

    private static void collectColumnRefs(Predicate predicate, Set<ColumnRef> refs) {
        if ("leaf".equals(predicate.kind)) {
            refs.add(predicate.column);
            return;
        }
        for (Predicate child : predicate.children) {
            collectColumnRefs(child, refs);
        }
    }

    private static ArrayNode resolvedColumns(AppliedSheet appliedSheet) {
        ArrayNode columns = arr();
        for (ColumnRef ref : appliedSheet.returnColumns) {
            Integer index = appliedSheet.resolved.get(ref);
            if (index != null) {
                columns.add(obj().put("label", ref.label).put("index", index));
            }
        }
        return columns;
    }

    // ---------------------------------------------------------------- matching

    private static Predicate match(Predicate predicate, JsonNode row, Map<ColumnRef, Integer> resolved,
                                   boolean caseSensitive, boolean trim) {
        if ("leaf".equals(predicate.kind)) {
            Integer column = resolved.get(predicate.column);
            if (column == null) {
                return null;
            }
            JsonNode value = cellValue(row, column);
            return matchesLeaf(predicate, value, caseSensitive, trim) ? predicate : null;
        }
        if ("and".equals(predicate.kind)) {
            Predicate first = null;
            for (Predicate child : predicate.children) {
                Predicate matched = match(child, row, resolved, caseSensitive, trim);
                if (matched == null) {
                    return null;
                }
                if (first == null) {
                    first = matched;
                }
            }
            return first;
        }
        for (Predicate child : predicate.children) {
            Predicate matched = match(child, row, resolved, caseSensitive, trim);
            if (matched != null) {
                return matched;
            }
        }
        return null;
    }

    private static boolean matchesLeaf(Predicate leaf, JsonNode value, boolean caseSensitive, boolean trim) {
        if (value == null || value.isNull()) {
            return false;
        }
        if (NUMERIC_OPS.contains(leaf.op)) {
            BigDecimal candidate;
            try {
                candidate = new BigDecimal(value.asText().trim());
            } catch (NumberFormatException notNumeric) {
                return false;
            }
            int comparison = candidate.compareTo(leaf.number);
            switch (leaf.op) {
                case "gt": return comparison > 0;
                case "gte": return comparison >= 0;
                case "lt": return comparison < 0;
                case "lte": return comparison <= 0;
                default: return comparison == 0;
            }
        }
        String candidate = value.asText();
        if (trim) {
            candidate = candidate.trim();
        }
        for (String expected : leaf.values) {
            String wanted = trim ? expected.trim() : expected;
            if (caseSensitive ? candidate.equals(wanted) : candidate.equalsIgnoreCase(wanted)) {
                return true;
            }
            if ("contains".equals(leaf.op)) {
                if (caseSensitive ? candidate.contains(wanted)
                    : candidate.toLowerCase(Locale.ROOT).contains(wanted.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- scan helpers

    private static ObjectNode hit(AppliedSheet appliedSheet, JsonNode row, int rowKey, Predicate matchedLeaf) {
        int matchedColumn = appliedSheet.resolved.get(matchedLeaf.column);
        ObjectNode hit = obj();
        hit.put("sheetId", appliedSheet.sheetId);
        hit.put("sheetName", appliedSheet.sheet.path("name").asText(""));
        hit.put("row", rowKey + 1);
        hit.put("address", a1(rowKey, matchedColumn));
        hit.put("matchedColumn", matchedLeaf.column.label);
        hit.set("matchedValue", rawValue(row, matchedColumn));
        ObjectNode values = obj();
        for (ColumnRef ref : appliedSheet.returnColumns) {
            Integer index = appliedSheet.resolved.get(ref);
            values.set(ref.label, index == null ? NullNode.instance : rawValue(row, index));
        }
        hit.set("values", values);
        return hit;
    }

    private static JsonNode rawValue(JsonNode row, Integer column) {
        if (column == null) {
            return NullNode.instance;
        }
        JsonNode cell = row.path(String.valueOf(column));
        return cell.has("v") ? cell.get("v").deepCopy() : NullNode.instance;
    }

    private static JsonNode cellValue(JsonNode row, int column) {
        JsonNode cell = row.path(String.valueOf(column));
        return cell.has("v") ? cell.get("v") : null;
    }

    private static boolean populated(JsonNode cell) {
        return cell != null && (!cell.path("f").asText("").isEmpty()
            || (cell.hasNonNull("v") && !cell.path("v").asText().trim().isEmpty()));
    }

    private static List<Integer> sortedNumericKeys(JsonNode node) {
        List<Integer> keys = new ArrayList<>();
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            keys.add(parseIndex(name, "cellData"));
        }
        Collections.sort(keys);
        return keys;
    }

    private static int parseIndex(String raw, String context) {
        try {
            int index = Integer.parseInt(raw);
            require(index >= 0, "QUERY_SPEC_INVALID: " + context + " 索引非法: " + raw);
            return index;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("QUERY_SPEC_INVALID: " + context + " 索引非法: " + raw);
        }
    }

    private static List<String> sheetOrder(JsonNode snapshot, JsonNode sheets) {
        List<String> order = new ArrayList<>();
        JsonNode declared = snapshot.path("sheetOrder");
        if (declared.isArray()) {
            for (JsonNode id : declared) {
                if (id.isTextual() && sheets.has(id.asText()) && !order.contains(id.asText())) {
                    order.add(id.asText());
                }
            }
        }
        Iterator<String> names = sheets.fieldNames();
        while (names.hasNext()) {
            String id = names.next();
            if (!order.contains(id)) {
                order.add(id);
            }
        }
        return order;
    }

    private static ArrayNode toArray(List<? extends JsonNode> nodes) {
        ArrayNode out = arr();
        for (JsonNode node : nodes) {
            out.add(node);
        }
        return out;
    }

    private static ObjectNode incomplete(ObjectNode out, String reason, int pageSize, int offset) {
        out.put("status", "INCOMPLETE");
        out.put("complete", false);
        out.put("reason", reason);
        out.set("sheets", arr());
        out.set("totals", obj().put("matched", 0).put("returned", 0).put("scannedRows", 0)
            .put("scannedCells", 0).put("pageSize", pageSize).put("offset", offset));
        out.set("hits", arr());
        ObjectNode pages = obj();
        pages.put("pageSize", pageSize);
        pages.put("offset", offset);
        pages.put("returned", 0);
        pages.putNull("nextCursor");
        out.set("pages", pages);
        out.set("warnings", arr());
        return out;
    }

    private static String a1(int row, int column) {
        return a1Column(column) + (row + 1);
    }

    private static String a1Column(int index) {
        StringBuilder out = new StringBuilder();
        for (int n = index + 1; n > 0; n = (n - 1) / 26) {
            out.insert(0, (char) ('A' + (n - 1) % 26));
        }
        return out.toString();
    }

    // ---------------------------------------------------------------- cursor

    private static final class Cursor {
        final String queryFingerprint;
        final String revision;
        final String digest;
        final int offset;

        Cursor(String queryFingerprint, String revision, String digest, int offset) {
            this.queryFingerprint = queryFingerprint;
            this.revision = revision;
            this.digest = digest;
            this.offset = offset;
        }
    }

    private static String encodeCursor(Cursor cursor) {
        ObjectNode node = obj().put("v", 1).put("q", cursor.queryFingerprint)
            .put("r", cursor.revision).put("d", cursor.digest).put("o", cursor.offset);
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(node.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static int decodeCursor(JsonNode node, String queryFingerprint, String revision, String digest) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return 0;
        }
        require(node.isTextual() && !node.asText().trim().isEmpty(), "QUERY_CURSOR_INVALID: cursor 必须为非空字符串");
        JsonNode decoded;
        try {
            byte[] bytes = Base64.getUrlDecoder().decode(node.asText());
            decoded = parse(new String(bytes, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException broken) {
            throw new IllegalArgumentException("QUERY_CURSOR_INVALID: cursor 无法解析");
        }
        JsonNode version = decoded.path("v");
        require(decoded.isObject() && version.isIntegralNumber() && version.asInt() == 1,
            "QUERY_CURSOR_INVALID: cursor 版本无效");
        require(queryFingerprint.equals(decoded.path("q").asText()),
            "QUERY_CURSOR_INVALID: cursor 与查询条件不一致");
        require(revision.equals(decoded.path("r").asText()) && digest.equals(decoded.path("d").asText()),
            "QUERY_CURSOR_STALE: 来源版本已变化，请从第一页重新查询");
        JsonNode offset = decoded.path("o");
        require(offset.isIntegralNumber() && offset.asInt() >= 0, "QUERY_CURSOR_INVALID: cursor 偏移无效");
        return offset.asInt();
    }

    // ---------------------------------------------------------------- value objects

    private static final class ColumnRef {
        final String label;
        final Integer index;

        private ColumnRef(String label, Integer index) {
            this.label = label;
            this.index = index;
        }

        static ColumnRef letter(String letter) {
            return new ColumnRef(letter, AgentTools.col(letter));
        }

        static ColumnRef index(int index) {
            return new ColumnRef(a1Column(index), index);
        }

        static ColumnRef name(String name) {
            return new ColumnRef(name, null);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof ColumnRef && label.equals(((ColumnRef) other).label)
                && Objects.equals(index, ((ColumnRef) other).index);
        }

        @Override
        public int hashCode() {
            return Objects.hash(label, index);
        }
    }

    private static final class Predicate {
        final String kind;
        final List<Predicate> children;
        final ColumnRef column;
        final String op;
        final List<String> values;
        final BigDecimal number;

        private Predicate(String kind, List<Predicate> children, ColumnRef column, String op,
                          List<String> values, BigDecimal number) {
            this.kind = kind;
            this.children = children;
            this.column = column;
            this.op = op;
            this.values = values;
            this.number = number;
        }

        static Predicate group(String kind, List<Predicate> children) {
            return new Predicate(kind, children, null, null, null, null);
        }

        static Predicate leaf(ColumnRef column, String op, List<String> values, BigDecimal number) {
            return new Predicate("leaf", null, column, op, values, number);
        }
    }

    private static final class AppliedSheet {
        final String sheetId;
        final JsonNode sheet;
        final JsonNode cellData;
        final Map<ColumnRef, Integer> resolved;
        final List<ColumnRef> returnColumns;

        AppliedSheet(String sheetId, JsonNode sheet, JsonNode cellData,
                     Map<ColumnRef, Integer> resolved, List<ColumnRef> returnColumns) {
            this.sheetId = sheetId;
            this.sheet = sheet;
            this.cellData = cellData;
            this.resolved = resolved;
            this.returnColumns = returnColumns;
        }
    }
}
