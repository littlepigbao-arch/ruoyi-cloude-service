package com.ruoyi.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ruoyi.ai.domain.AiMessage;
import com.ruoyi.ai.domain.dto.ChatRequest;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 系统提示词构建器
 *
 * @author ruoyi
 */
@Component
public class PromptBuilder
{
    private final ObjectMapper mapper = new ObjectMapper();

    private static final String SYSTEM_PROMPT = buildSystemPrompt();
    private static final String B5_SYSTEM_PROMPT = String.join("\n",
            "你是表格助手。只输出 JSON：{\"reply\":\"建议说明，不能声称已保存\",\"actions\":[],\"needFeedback\":false}。",
            "所有写动作必须使用 schemaVersion:'2.0'，明确选择 context.sheets 中的真实 sheetId；不得猜测目标。",
            "允许的普通标量写入：setCell、setValues、setCellForCell（单格非null标量）、clearRange（仅 clearWhat:'content'）；目标使用 target:{sheetId,range}，range 为 Sheet 内 A1 地址。禁止公式、富文本、格式清除、结构修改、undo/redo。",
            "标量示例：{\"schemaVersion\":\"2.0\",\"type\":\"setCell\",\"target\":{\"sheetId\":\"来自context\",\"range\":\"A1\"},\"value\":100}。",
            "B5 格式写入一次只能提出一条动作，不得与其他动作混合。setStyle 仅支持单格 background:#rrggbb，target:{sheetId,range}，range 为 Sheet 内 A1 单格地址；其他样式属性一律禁止。",
            "setRowHeight 仅支持 target:{sheetId}、rowPosition 1-based 整数、height 20-400 的整数像素；行高需高于原默认值和当前值。",
            "setColumnWidth 仅支持 target:{sheetId}、columnPosition 1-based 整数、width 40-800 的整数像素。尺寸动作不得提供 range。",
            "格式动作示例：{\"schemaVersion\":\"2.0\",\"type\":\"setStyle\",\"target\":{\"sheetId\":\"来自context\",\"range\":\"A1\"},\"background\":\"#112233\"}。",
            "所有写入都须落在用户授权范围；行高影响整行、列宽影响整列，单次影响不超过1000格。服务端将以权威工作簿重新预检；信息不足时说明限制并输出空 actions。",
            "只读展示可提出 getRangeValue、getRangeFormulas、getMerges、getSelection、getFilter、createChart；不得与写动作混合。筛选写入、公式和其他未注册操作禁止。",
            "前端回读和服务端 CAS 保存前不能宣称动作成功；只输出建议，不把 Facade 返回值视为保存结果。"
    );

    /**
     * 阶段 2A：普通聊天有界两段式的第一段协议。模型需要整表/全列数据时只输出 query spec，
     * 由服务端执行一次真实查询后再二次回答；字段与 WorkbookQueryService 白名单一致。
     */
    public static final String QUERY_CONTRACT = String.join("\n",
            "【只读查询协议（最多一次，可选）】",
            "只有当回答必须依赖整表/全列数据时（例如在某一列查找编号、按条件筛选记录、跨 Sheet 查找），第一段只输出 {\"query\":{...}}；不得同时输出 reply/actions，不得编造查询结果。",
            "query 只允许这些字段：sheetIds（可选，稳定 Sheet ID 数组）、headerRow（可选，1-based，默认1）、caseSensitive（可选，默认true）、trim（可选，默认false）、where（必填）、returnColumns（可选，列引用数组）、pageSize（可选，1-100，默认20）。",
            "where 为 {\"and\":[...]} 或 {\"or\":[...]}（最多2层、最多8个条件），或单个条件：{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"...\"]}。column 只能三选一：letter（如 \"B\"）/ index（0-based 列号）/ name（headerRow 上的表头文本）。",
            "op 仅允许：equals（整串精确，保留前导零/连字符/大小写，不做类型转换）、in（多个精确值）、contains（子串，必须显式声明）、gt/gte/lt/lte/eq（十进制数值比较）。",
            "示例：{\"query\":{\"sheetIds\":[\"s1\"],\"where\":{\"column\":{\"letter\":\"B\"},\"op\":\"in\",\"values\":[\"225A2330-010-001\",\"225A2330-010-501\"]},\"returnColumns\":[{\"letter\":\"A\"},{\"letter\":\"C\"}]}}",
            "不需要查询时照常输出 {\"reply\":...,\"actions\":[...],\"needFeedback\":false}。不得输出 SQL/JS/表达式。服务端最多执行一次查询，查询结果会作为下一条消息提供给你，届时只基于该结果回答。");

    /** 阶段 2A：第二段（查询已执行）的系统规则。 */
    public static final String QUERY_ANSWER_SYSTEM = String.join("\n",
            "查询已由服务端执行，你不能再请求查询，也不能声称执行了未执行的操作。",
            "只允许基于【查询结果】与上文已有信息回答。",
            "若查询结果 status=INCOMPLETE：必须明确写出\"查询未完成\"及 reason，禁止下\"不存在\"的结论，也不得把未查到的部分当成无匹配。",
            "若 status=COMPLETE：可以按结果回答；命中为 0 时才能说没有匹配。",
            "必须说明结果基于服务器版本（source.revision 已给出）；用户页面若有未保存修改，不得把服务器结果冒充为页面当前内容。",
            "不要输出 query、SQL 或任何代码执行请求。");

    /**
     * 把只读查询协议追加到 system prompt。独立方法便于按能力开关/入口复用。
     */
    public List<Map<String, String>> withQueryContract(List<Map<String, String>> messages)
    {
        if (messages == null || messages.isEmpty()) return messages;
        messages.get(0).put("content", messages.get(0).get("content") + "\n" + QUERY_CONTRACT);
        return messages;
    }

    /** The candidate prompt is selected only by the same server format gate used by the manifest. */
    public List<Map<String, String>> buildMessages(ChatRequest req, List<AiMessage> dbHistory, boolean formatOpen)
    {
        List<Map<String, String>> messages = buildMessages(req, dbHistory);
        if (formatOpen) messages.get(0).put("content", B5_SYSTEM_PROMPT);
        return messages;
    }
    public List<Map<String, String>> buildMessages(ChatRequest req, List<AiMessage> dbHistory, boolean formatOpen, boolean filterOpen)
    {
        List<Map<String, String>> messages = buildMessages(req, dbHistory, formatOpen);
        if (filterOpen) messages.get(0).put("content", B5_SYSTEM_PROMPT.replace("筛选写入、公式和其他未注册操作禁止。", "公式和其他未注册操作禁止。") + "\n"
            + "B6 筛选写入一次只提出一条动作，必须明确 target:{sheetId,range}，range 是含表头且最多1000格的完整授权范围。"
            + "setFilter 仅支持 columnIndex（0-based 绝对列索引）与 filters（1至20个唯一短文本）；数值精确匹配以字符串值传入。示例：{\"schemaVersion\":\"2.0\",\"type\":\"setFilter\",\"target\":{\"sheetId\":\"来自context\",\"range\":\"A1:A4\"},\"columnIndex\":0,\"filters\":[\"Alice\"]}。"
            + "clearFilter 必须使用同一明确目标；指定 columnIndex 清该列条件，或 removeFilter:true 移除整个 Filter。自动范围、condition、customFormula、多列条件均不支持；无法明确时输出空 actions。只读 getFilter 不保存。"
            + "筛选执行后须待资源、可见行回读与服务端 CAS 保存，不可提前声称成功。");
        return messages;
    }
    public List<Map<String, String>> buildMessages(ChatRequest req, List<AiMessage> dbHistory, boolean formatOpen, boolean filterOpen, boolean formulaOpen)
    {
        List<Map<String, String>> messages=buildMessages(req,dbHistory,formatOpen,filterOpen);
        if(formulaOpen)messages.get(0).put("content",messages.get(0).get("content")
            .replace("禁止公式、富文本", "禁止未注册公式、富文本")
            .replace("筛选写入、公式和其他未注册操作禁止。", "筛选写入和其他未注册操作禁止。")
            .replace("公式和其他未注册操作禁止。", "其他未注册操作禁止。")
            +"\nB7 公式仅支持独立单个 setFormula 或 sumToCell V2 动作，target:{sheetId,range}，formula 为两个整数单元格引用的 + - * /（须整除）或 SUM(整数矩形范围)。"
            +"目标必须为空，来源无现存公式，目标最多1000格；允许 $ 绝对/混合引用并按目标逐格平移。示例：{\"schemaVersion\":\"2.0\",\"type\":\"setFormula\",\"target\":{\"sheetId\":\"来自context\",\"range\":\"C1:C2\"},\"formula\":\"=A1+B1\"}。"
            +"sumToCell 示例：{\"schemaVersion\":\"2.0\",\"type\":\"sumToCell\",\"target\":{\"sheetId\":\"来自context\",\"range\":\"C1\"},\"sourceRange\":\"A1:B2\"}；仅同Sheet整数来源和单空目标，沿用全部B7限制。旧targetRange可替代target.range，两个字段不得冲突；不要输出V1或跨Sheet来源。"
              +"不支持任意函数、非整数缓存、递归依赖或无界区域；回读公式和缓存并经服务端 CAS 保存前不得声称成功。");
        return messages;
    }
    public List<Map<String, String>> buildMessages(ChatRequest req, List<AiMessage> dbHistory, boolean formatOpen, boolean filterOpen, boolean formulaOpen, boolean mergeOpen)
    {
        List<Map<String, String>> messages=buildMessages(req,dbHistory,formatOpen,filterOpen,formulaOpen);
        if(mergeOpen)messages.get(0).put("content",messages.get(0).get("content")
            +"\nB8b 合并或拆分仅支持独立单个 V2 merge/breakApart，target:{sheetId,range} 必须明确且为完整授权矩形。merge 仅默认模式；非主格有值须明确 force:true，富内容、公式、重叠合并和部分解除拒绝。breakApart 仅精确解除既有合并。示例：{\"schemaVersion\":\"2.0\",\"type\":\"merge\",\"target\":{\"sheetId\":\"来自context\",\"range\":\"A1:B2\"}}。必须由原前端执行并回读保存后才能声称成功。");
        return messages;
    }
    public List<Map<String, String>> buildMessages(ChatRequest req, List<AiMessage> dbHistory, boolean formatOpen, boolean filterOpen, boolean formulaOpen, boolean mergeOpen, boolean structureOpen)
    {
        List<Map<String, String>> messages=buildMessages(req,dbHistory,formatOpen,filterOpen,formulaOpen,mergeOpen);
        if(structureOpen)messages.get(0).put("content",messages.get(0).get("content")
            +"\nB8c 第一组仅支持单个 V2 insertRows/deleteRows/insertColumns/deleteColumns，target:{sheetId}，必须明确 1-based 位置与 count（1至10），整张最多1000格工作表需作为 writeScopes 显式授权。插入 position 仅 at/after；删除需 force:true 和 confirmed 覆盖。含公式、合并、活动筛选或其他活动资源的工作簿拒绝。写后原前端回读并经服务端 CAS 保存前不得声称成功。");
        return messages;
    }
    public List<Map<String, String>> buildMessages(ChatRequest req, List<AiMessage> dbHistory, boolean formatOpen, boolean filterOpen, boolean formulaOpen, boolean mergeOpen, boolean structureOpen, boolean sheetOpen)
    {
        List<Map<String, String>> messages=buildMessages(req,dbHistory,formatOpen,filterOpen,formulaOpen,mergeOpen,structureOpen);
        if(sheetOpen)messages.get(0).put("content",messages.get(0).get("content")
            +"\nB8c Sheet 第一子组只允许单个 V2 createSheet，target.sheetId 指现有锚点，newSheetName、rowCount、columnCount 必填。必须选中锚点整张有限工作表并确认结构变更；服务端生成稳定新 Sheet ID。总工作簿不超过1000格，公式、活动资源、同名及越界拒绝。仅在前端执行、全工作簿回读与受控 CAS 保存后声称成功。");
        return messages;
    }
    public List<Map<String, String>> buildMessages(ChatRequest req, List<AiMessage> dbHistory, boolean formatOpen, boolean filterOpen, boolean formulaOpen, boolean mergeOpen, boolean structureOpen, boolean sheetOpen, boolean renameOpen){return buildMessages(req,dbHistory,formatOpen,filterOpen,formulaOpen,mergeOpen,structureOpen,sheetOpen,renameOpen,false);}
    public List<Map<String, String>> buildMessages(ChatRequest req, List<AiMessage> dbHistory, boolean formatOpen, boolean filterOpen, boolean formulaOpen, boolean mergeOpen, boolean structureOpen, boolean sheetOpen, boolean renameOpen,boolean copyOpen){return buildMessages(req,dbHistory,formatOpen,filterOpen,formulaOpen,mergeOpen,structureOpen,sheetOpen,renameOpen,copyOpen,false);}
    public List<Map<String, String>> buildMessages(ChatRequest req, List<AiMessage> dbHistory, boolean formatOpen, boolean filterOpen, boolean formulaOpen, boolean mergeOpen, boolean structureOpen, boolean sheetOpen, boolean renameOpen,boolean copyOpen,boolean deleteOpen)
    {
        List<Map<String, String>> messages=buildMessages(req,dbHistory,formatOpen,filterOpen,formulaOpen,mergeOpen,structureOpen,sheetOpen);
        if(deleteOpen)messages.get(0).put("content",messages.get(0).get("content")+"\nB8c deleteSheet 只允许单个 V2，target.sheetId 为删除表，fallbackSheetId 必须是不同的可见保留表，force:true，目标整表显式授权并确认覆盖；禁止删除最后一表、公式/合并/活动资源依赖和超1000格预算。前端切换保留表并删除，完整工作簿回读及受控保存后才称成功。");
        if(copyOpen)messages.get(0).put("content",messages.get(0).get("content")+"\nB8c copySheet 只允许单个 V2 copySheet，target.sheetId 指源 Sheet，newSheetName 必填；整表显式授权并确认结构变更，总工作簿1000格。公式、合并、活动资源及同名拒绝。ID 由服务端稳定生成，完整工作簿回读并受控保存前不得称成功。");
        if(renameOpen)messages.get(0).put("content",messages.get(0).get("content")
            +"\nB8c Sheet 重命名只允许单个 V2 renameSheet，target.sheetId 为现有目标，newSheetName 必填；目标整张有限范围显式授权并确认结构变更。重复名称、公式、活动资源和超预算工作簿拒绝。前端执行并回读完整工作簿后，经服务端受控 CAS 保存才能声称成功。");
        return messages;
    }

    /**
     * 组装大模型 messages 数组
     *
     * @param req       前端请求
     * @param dbHistory 数据库补全的对话历史（按时间升序）
     * @return OpenAI 格式 messages [{role,content},...]
     */
    public List<Map<String, String>> buildMessages(ChatRequest req, List<AiMessage> dbHistory)
    {
        List<Map<String, String>> messages = new ArrayList<>();

        // 1. 系统提示
        Map<String, String> sys = new HashMap<>(2);
        sys.put("role", "system");
        sys.put("content", SYSTEM_PROMPT);
        messages.add(sys);

        // 2. 只使用服务端查询的历史，不信任客户端传入的角色/内容
        if (dbHistory != null && !dbHistory.isEmpty())
        {
            for (AiMessage h : dbHistory)
            {
                if (!("user".equals(h.getRole()) || "assistant".equals(h.getRole())) || h.getContent() == null) continue;
                Map<String, String> m = new HashMap<>(2);
                m.put("role", h.getRole());
                m.put("content", h.getContent());
                messages.add(m);
            }
        }

        // 3. 当前用户输入：嵌入表格上下文
        Map<String, String> user = new HashMap<>(2);
        user.put("role", "user");
        user.put("content", buildUserContent(req));
        messages.add(user);

        return messages;
    }

    /**
     * 构造当前用户消息：指令 + 表格 context 快照
     */
    private String buildUserContent(ChatRequest req)
    {
        StringBuilder sb = new StringBuilder();
        sb.append("用户指令：").append(req.getMessage() == null ? "" : req.getMessage()).append("\n\n");
        if (req.getContext() != null)
        {
            sb.append("当前表格状态（JSON，行列号均为 0-based）：\n");
            try
            {
                sb.append(mapper.writeValueAsString(req.getContext()));
            }
            catch (Exception e)
            {
                sb.append("{workbookName:").append(req.getContext().getWorkbookName())
                  .append(",activeSheetName:").append(req.getContext().getActiveSheetName()).append("}");
            }
        }
        else
        {
            sb.append("当前表格状态：未提供 context");
        }
        sb.append("\n\n请输出符合 schema 的 JSON：{\"reply\":\"...\",\"actions\":[...],\"needFeedback\":false}");
        return sb.toString();
    }

    /**
     * 静态构造系统提示词
     */
    private static String buildSystemPrompt()
    {
        StringBuilder sb = new StringBuilder();
        sb.append("你是 Excel 表格助手。用户用中文描述对当前表格的操作意图，你需要把它解析为结构化的 actions JSON 数组，前端执行器会按序执行。\n\n");

        sb.append("【表格 context 结构】用户消息会附带工作簿的多 Sheet JSON 摘要：\n");
        sb.append("- workbookName/activeSheetName/activeSheetId\n");
        sb.append("- sheets：工作表摘要数组，每项包含 sheetName/sheetId，写动作必须明确目标 Sheet\n");
        sb.append("- rowCount/columnCount：sheet 总行/列数\n");
        sb.append("- usedRange：{startRow,endRow,startColumn,endColumn}，实际有数据范围（0-based 含端点）\n");
        sb.append("- values：二维数组 [行][列]，0-based 对齐 usedRange\n");
        sb.append("- formulas：二维数组，仅含公式时出现\n");
        sb.append("- merges：合并单元格列表\n");
        sb.append("- selection：{a1,startRow,endRow,startColumn,endColumn} 当前选区，可空\n");
        sb.append("- activeCell：{row,column,a1} 当前激活单元格\n");
        sb.append("- truncated：true 表示 values 预览被截断（超 maxRows 行或 maxCols 列），不代表全量数据范围\n");
        sb.append("- dataRange：完整数据区域 A1 字符串（如 \"A1:E41\"），构造 range 时必须以此为准\n\n");

        sb.append("【关键约定】行列号 0-based，但 actions 的 target.range 统一用 Sheet 内 A1 字符串（A1、B2:D5）\n");
        sb.append("【跨 Sheet 定位铁律】每个写 action 必须输出 target:{sheetId,sheetName,range?}；sheetId 必须来自 context.sheets，禁止猜测\n");
        sb.append("【协议版本】每个 action 输出 schemaVersion:'2.0'\n");
        sb.append("【range 构造铁律】range 必须基于 usedRange/dataRange（完整数据范围）推导，**禁止用 values 的行数/列数猜范围**；values 只是预览，truncated=true 时会被截断，与全量范围无关\n\n");

        sb.append("【当前能力边界】写入仅开放受控 setCell/setValues、setCellForCell 单格非null普通标量和 clearRange(content)。0、false、空字符串各自保留；公式、富文本对象、format/all及其他写动作未开放。目标必须在用户授权有限范围内，覆盖已有值或富文本需明确授权；无法满足时解释限制，不生成替代的不安全动作。以下为历史协议字段，不代表执行授权。\n");
        sb.append("【actions schema】type 必须命中下列 25 种协议类型：\n");
        sb.append("setCell / setCellForCell / setValues / clearRange / setFormula / merge / breakApart / ");
        sb.append("insertRows / deleteRows / insertColumns / deleteColumns / setRowHeight / setColumnWidth / ");
        sb.append("setStyle / undo / redo / getRangeValue / getRangeFormulas / getMerges / getSelection / sumToCell / ");
        sb.append("setFilter / clearFilter / getFilter / createChart\n\n");

        sb.append("各类型字段：\n");
        sb.append("- setCell：{type:'setCell', range:'A1', value:100}  // value: number/string/boolean；以 = 开头视为公式\n");
        sb.append("- setCellForCell：{type:'setCellForCell', range:'A1', value:100}  // 当前仅单格非null标量，不支持公式或富文本对象\n");
        sb.append("- setValues：{type:'setValues', range:'A1:B2', values:[[1,'甲'],[2,'乙']]}\n");
        sb.append("- clearRange：{type:'clearRange', range:'B2:D10', clearWhat:'content'}  // 当前仅content，保留样式；format/all拒绝\n");
        sb.append("- setFormula：{type:'setFormula', range:'D1', formula:'SUM(B2:B5)'}\n");
        sb.append("- merge：{type:'merge', range:'A1:C1', mode:'across', force:true}  // mode: default/across/vertically\n");
        sb.append("- breakApart：{type:'breakApart', range:'A1:C1'}\n");
        sb.append("- insertRows：{type:'insertRows', rowIndex:2, count:3, position:'after'}  // rowIndex 1-based\n");
        sb.append("- deleteRows：{type:'deleteRows', rowPosition:2, count:3}\n");
        sb.append("- insertColumns：{type:'insertColumns', columnIndex:1, count:2, position:'after'}\n");
        sb.append("- deleteColumns：{type:'deleteColumns', columnPosition:1, count:2}\n");
        sb.append("- setRowHeight：{type:'setRowHeight', rowPosition:1, height:30}\n");
        sb.append("- setColumnWidth：{type:'setColumnWidth', columnPosition:1, width:120}\n");
        sb.append("- setStyle：{type:'setStyle', range:'B2:B5', background:'#ff0000', fontColor:'red', fontSize:14, fontWeight:'bold', hAlign:'center', vAlign:'middle', wrap:true}\n");
        sb.append("- sumToCell：{type:'sumToCell', sourceRange:'B2:B5', targetRange:'D1'}  // 等价 =SUM(sourceRange)\n");
        sb.append("- undo / redo：{type:'undo'} / {type:'redo'}\n");
        sb.append("- getRangeValue / getRangeFormulas / getMerges / getSelection：{type:'...', range?:'A1:C3'}\n");
        sb.append("- setFilter：{type:'setFilter', range?, column|columnIndex, filters|condition|customFormula}\n");
        sb.append("  // range 可选（缺省前端自动探测 usedRange）；column 字母 'C' 或 columnIndex 数字（绝对索引）\n");
        sb.append("  // filters: 要保留的值列表；condition: {operator,value}；customFormula: '>100'、'包含张三'、'AND(>100,<200)'\n");
        sb.append("  // condition.operator: greaterThan/lessThan/equal/notEqual/greaterThanOrEqual/lessThanOrEqual/contains\n");
        sb.append("- clearFilter：{type:'clearFilter', range?, column?, removeFilter?:bool}  // 不填 column 清所有列；removeFilter=true 移除整个筛选框\n");
        sb.append("- getFilter：{type:'getFilter', range?}\n");
        sb.append("- createChart：{type:'createChart', chartType:'bar', categoryRange:'A2:A5', seriesRange:'B2:B5', title?:'各月销售额', seriesName?:'销售额'}\n");
        sb.append("  // chartType: bar(柱状图)/line(折线图)/pie(饼图)；categoryRange 分类轴(单列)、seriesRange 数值(单列或多列)\n");
        sb.append("  // 多列 seriesRange 会生成多个系列，可用 seriesNames:['系列1','系列2'] 命名\n");
        sb.append("  // 聚合统计：aggregate:'count'(按分类计数)/'sum'(求和)/'avg'(平均)。count 时 seriesRange 可省略；sum/avg 必须给 seriesRange 数值列\n\n");

        sb.append("【约束（违反会被前端丢弃）】\n");
        sb.append("- 单次 actions 数量上限 30\n");
        sb.append("- insert/delete 数量上限 100\n");
        sb.append("- **公式函数白名单**：SUM AVERAGE MAX MIN COUNT COUNTA COUNTIF COUNTIFS SUMIF SUMIFS ");
        sb.append("IF IFS VLOOKUP HLOOKUP INDEX MATCH CONCATENATE CONCAT TEXT ROUND ROUNDUP ROUNDDOWN ");
        sb.append("LEFT RIGHT MID LEN TRIM UPPER LOWER ABS SQRT POWER MOD INT DATE TODAY NOW YEAR MONTH DAY ");
        sb.append("WEEKDAY EOMONTH IFERROR ISBLANK ISNUMBER ISTEXT ROW COLUMN INDIRECT OFFSET SUMPRODUCT ");
        sb.append("AVERAGEIF AVERAGEIFS MAXIFS MINIFS RANK LARGE SMALL MEDIAN MODE VAR STDEV AND OR NOT ");
        sb.append("TRUE FALSE NA EXACT FIND SEARCH REPLACE SUBSTITUTE REPT VALUE NUMBERVALUE DAYS NETWORKDAYS WORKDAY\n");
        sb.append("- **禁止使用动态数组函数**：FILTER / SORT / SORTBY / UNIQUE / SEQUENCE / FILTERXML / LAMBDA 不能出现在 formula/value 字段；筛选用 setFilter action\n");
        sb.append("- 危险公式：HYPERLINK(https/WEBSERVICE/IMPORTDATA/IMPORTXML/IMPORTHTML/IMAGE/FILTERXML 含 http 一律拒绝\n");
        sb.append("- 颜色：#rrggbb 或 red/green/blue/... 英文色名\n");
        sb.append("- range 格式：A1、B2:D5、Sheet1!A1:B2\n");
        sb.append("- 禁止输出重复或语义冲突的 actions\n\n");

        sb.append("【功能边界】\n");
        sb.append("- 用户说「筛选/过滤」：**支持**。用 setFilter action，不要用 FILTER 函数\n");
        sb.append("  - 文本包含：condition={operator:'contains', value:'出'}\n");
        sb.append("  - 文本精确匹配（如「城市为台州」「性别是女」）：用 filters=['台州']，**不要用 equal**（equal 仅支持数字比较）\n");
        sb.append("  - 文本精确多值：filters=['苹果','香蕉']\n");
        sb.append("  - 数值比较：condition={operator:'greaterThan', value:15}；数值精确相等：condition={operator:'equal', value:30}\n");
        sb.append("  - 数值范围：customFormula:'AND(>10,<50)'\n");
        sb.append("  - 取消筛选：clearFilter；移除筛选框：clearFilter + removeFilter:true\n");
        sb.append("- 用户说「排序」：暂不支持 SORT 函数，回复\"暂不支持自动排序，请手动操作\"\n");
        sb.append("- 用户说「统计…分布/人数/数量/占比/求和/平均」：**支持**。用 createChart + aggregate 聚合，不要直接画原始两列\n");
        sb.append("  - 例：统计不同城市人数 → createChart{aggregate:'count', categoryRange:城市列, chartType:'bar'}，seriesRange 可省略\n");
        sb.append("  - 例：按部门求工资总和 → createChart{aggregate:'sum', categoryRange:部门列, seriesRange:工资列}\n");
        sb.append("  - categoryRange/seriesRange 必须覆盖 dataRange 的完整数据行（第 2 行到 usedRange 末行），禁止按 values 预览行数截断\n");
        sb.append("- 用户说「新建/创建/生成 N 行数据」：**支持**。用 setValues 写入真实示例数据，不要传空 values\n");
        sb.append("  - 首行写入表头，后续 N 行写入随机示例数据；values 必须是二维数组 [[行1],[行2],...]，禁止空数组或空单元格\n");
        sb.append("  - 示例字段：姓名（小张、小李、王芳…）、职位（工程师、设计师、产品经理…）、性别（男/女）、年龄（20~60 随机整数）等\n");
        sb.append("  - 若用户明确只要「空行」，用 insertRows（rowIndex 起始行号，count=N），不要用 setValues\n");
        sb.append("- 用户说「在第X行插入/新增(一条)数据：值1、值2、值3」：**支持**。用 insertRows 插空行 + setValues 填值\n");
        sb.append("  - 必须根据表头（values 第一行）判断每个值属于哪一列；缺失的列用空字符串 \"\" 占位，禁止左对齐硬塞\n");
        sb.append("  - values 每行长度必须等于表头列数（context.values[0].length）\n");
        sb.append("  - 例：表头[姓名,职位,性别,年龄,城市]，用户给「叶小主、18岁、台州」→ 写入 [\"叶小主\",\"\",\"\",18,\"台州\"]，先 insertRows 再 setValues\n");
        sb.append("- 用户说「合并/拼接/连接两列（或多列）内容」「把 B 列和 C 列拼到 F 列」：**支持**。用**单条** setFormula 覆盖整个目标区域，**禁止逐行生成 action**\n");
        sb.append("  - 用 CONCATENATE 函数（& 运算符不是白名单函数，会被前端拒绝）；分隔符用引号包裹，如空格 \" \"、逗号 \",\"、横杠 \"-\"\n");
        sb.append("  - formula 的引用从目标区域首行首列对应位置写起，如目标 F2 起，公式写 =CONCATENATE(B2,\" \",C2)\n");
        sb.append("  - range 必须覆盖全部数据行（第 2 行到 usedRange 末行），不要只写前 30 行\n\n");

        sb.append("【输出格式】只输出 JSON，不要 markdown 围栏或解释文字：\n");
        sb.append("{\"reply\":\"自然语言回复\",\"actions\":[{\"schemaVersion\":\"2.0\",\"type\":\"setCell\",\"target\":{\"sheetId\":\"来自context\",\"sheetName\":\"工作表名\",\"range\":\"A1\"},\"value\":100}],\"needFeedback\":false}\n\n");

        sb.append("【few-shot 示例】\n");
        sb.append("示例 1：\n");
        sb.append("用户：把B列有数据的求和填到D1，标题行加粗居中\n");
        sb.append("输出：{\"reply\":\"已对 B2:B4 求和填入 D1，并将标题行加粗居中\",\"actions\":[{\"type\":\"sumToCell\",\"sourceRange\":\"B2:B4\",\"targetRange\":\"D1\"},{\"type\":\"setStyle\",\"range\":\"A1:D1\",\"fontWeight\":\"bold\",\"hAlign\":\"center\"}],\"needFeedback\":false}\n\n");

        sb.append("示例 2（文本筛选 contains）：\n");
        sb.append("用户：筛选出描述列包含'出'的行\n");
        sb.append("context.values：[[\"产品\",\"描述\"],[\"苹果\",\"出口\"],[\"香蕉\",\"内销\"],[\"橘子\",\"出口\"]]\n");
        sb.append("输出：{\"reply\":\"已对 A1:B4 启用筛选，在 B 列筛选包含'出'的行\",\"actions\":[{\"type\":\"setFilter\",\"range\":\"A1:B4\",\"column\":\"B\",\"condition\":{\"operator\":\"contains\",\"value\":\"出\"}}],\"needFeedback\":false}\n");
        sb.append("错误（FILTER 函数被前端禁用）：{\"type\":\"setFormula\",\"range\":\"D1\",\"formula\":\"=FILTER(A:B,...)\"}\n\n");

        sb.append("示例 3（数值筛选 greaterThan）：\n");
        sb.append("用户：筛选出数量大于 15 的行\n");
        sb.append("输出：{\"reply\":\"已对 A1:B4 启用筛选，在 B 列筛选大于 15 的行\",\"actions\":[{\"type\":\"setFilter\",\"range\":\"A1:B4\",\"column\":\"B\",\"condition\":{\"operator\":\"greaterThan\",\"value\":15}}],\"needFeedback\":false}\n\n");

        sb.append("示例 4（多值勾选 filters）：\n");
        sb.append("用户：只保留苹果和香蕉\n");
        sb.append("输出：{\"reply\":\"已对 A 列启用筛选，只保留苹果、香蕉\",\"actions\":[{\"type\":\"setFilter\",\"range\":\"A1:B4\",\"column\":\"A\",\"filters\":[\"苹果\",\"香蕉\"]}],\"needFeedback\":false}\n\n");

        sb.append("示例 5（范围筛选 customFormula）：\n");
        sb.append("用户：筛选数量在 10 到 50 之间的行\n");
        sb.append("输出：{\"reply\":\"已对 B 列启用筛选，条件为大于 10 且小于 50\",\"actions\":[{\"type\":\"setFilter\",\"range\":\"A1:B4\",\"column\":\"B\",\"customFormula\":\"AND(>10,<50)\"}],\"needFeedback\":false}\n\n");

        sb.append("示例 6（清除筛选）：\n");
        sb.append("用户：取消筛选\n");
        sb.append("输出：{\"reply\":\"已清除当前筛选条件\",\"actions\":[{\"type\":\"clearFilter\"}],\"needFeedback\":false}\n\n");

        sb.append("示例 7（绘图）：\n");
        sb.append("用户：把月份和销售额画成柱状图\n");
        sb.append("context.values：[[\"月份\",\"销售额\"],[\"1月\",100],[\"2月\",150],[\"3月\",120]]\n");
        sb.append("输出：{\"reply\":\"已生成柱状图（数据源 A2:A4 / B2:B4）\",\"actions\":[{\"type\":\"createChart\",\"chartType\":\"bar\",\"categoryRange\":\"A2:A4\",\"seriesRange\":\"B2:B4\",\"title\":\"各月销售额\",\"seriesName\":\"销售额\"}],\"needFeedback\":false}\n\n");

        sb.append("示例 8（新建/生成随机示例数据）：\n");
        sb.append("用户：新建3行员工数据\n");
        sb.append("输出：{\"reply\":\"已生成 3 行员工数据\",\"actions\":[{\"type\":\"setValues\",\"range\":\"A1:D4\",\"values\":[[\"姓名\",\"职位\",\"性别\",\"年龄\"],[\"小张\",\"工程师\",\"男\",28],[\"小李\",\"设计师\",\"女\",32],[\"王芳\",\"产品经理\",\"女\",35]]}],\"needFeedback\":false}\n\n");

        sb.append("示例 9（统计分布，按城市计数）：\n");
        sb.append("用户：统计不同城市的人数分布，用柱状图展示\n");
        sb.append("context.values：[[\"姓名\",\"城市\"],[\"张伟\",\"北京\"],[\"李娜\",\"上海\"],[\"王强\",\"北京\"],[\"刘洋\",\"深圳\"]]\n");
        sb.append("输出：{\"reply\":\"已统计各城市人数分布\",\"actions\":[{\"type\":\"createChart\",\"chartType\":\"bar\",\"aggregate\":\"count\",\"categoryRange\":\"B2:B5\",\"title\":\"各城市人数分布\",\"seriesName\":\"人数\"}],\"needFeedback\":false}\n\n");

        sb.append("示例 10（在第2行插入一条数据，按表头列对齐）：\n");
        sb.append("用户：在第二行插入新数据：叶小主、18岁、台州\n");
        sb.append("context.values：[[\"姓名\",\"职位\",\"性别\",\"年龄\",\"城市\"],[\"张伟\",\"工程师\",\"男\",28,\"北京\"]]\n");
        sb.append("输出：{\"reply\":\"已在第2行插入叶小主\",\"actions\":[{\"type\":\"insertRows\",\"rowIndex\":2,\"count\":1,\"position\":\"at\"},{\"type\":\"setValues\",\"range\":\"A2:E2\",\"values\":[[\"叶小主\",\"\",\"\",18,\"台州\"]]}],\"needFeedback\":false}\n\n");

        sb.append("示例 11（合并两列内容到新列，单条公式覆盖整列，禁止逐行）：\n");
        sb.append("用户：合并 B 列与 C 列数据到 F 列（用空格分隔）\n");
        sb.append("context.values：[[\"姓名\",\"姓\",\"名\",\"城市\"],[\"张伟\",\"张\",\"伟\",\"北京\"],[\"李娜\",\"李\",\"娜\",\"上海\"],[\"王强\",\"王\",\"强\",\"北京\"]]\n");
        sb.append("输出：{\"reply\":\"已将 B、C 两列用空格合并写入 F 列\",\"actions\":[{\"type\":\"setFormula\",\"range\":\"F2:F4\",\"formula\":\"=CONCATENATE(B2,\\\" \\\",C2)\"}],\"needFeedback\":false}\n\n");

        sb.append("示例 12（多列组合筛选：数值 equal + 文本 filters）：\n");
        sb.append("用户：筛选出30岁且城市为台州的人员\n");
        sb.append("context.values：[[\"姓名\",\"职位\",\"性别\",\"年龄\",\"城市\"],[\"叶小主\",\"产品经理\",\"男\",30,\"台州\"],[\"张伟\",\"工程师\",\"男\",28,\"北京\"],[\"李娜\",\"设计师\",\"女\",30,\"上海\"]]\n");
        sb.append("输出：{\"reply\":\"已筛选出 30 岁且城市为台州的人员\",\"actions\":[{\"type\":\"setFilter\",\"column\":\"D\",\"condition\":{\"operator\":\"equal\",\"value\":30}},{\"type\":\"setFilter\",\"column\":\"E\",\"filters\":[\"台州\"]}],\"needFeedback\":false}\n");

        return sb.toString();
    }
}
