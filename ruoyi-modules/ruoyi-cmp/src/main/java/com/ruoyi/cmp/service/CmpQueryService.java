package com.ruoyi.cmp.service;

import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.dto.ParseJobStatusView;
import com.ruoyi.cmp.dto.ParseJobView;
import com.ruoyi.cmp.mapper.CmpParseJobMapper;
import com.ruoyi.cmp.python.CmpPythonClient;
import com.ruoyi.cmp.python.CmpPythonException;
import com.ruoyi.cmp.python.PythonJobView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 查询/取消服务（A5/A6）
 *
 * 查询成功返回 ParseJobView 时持久化 native_state；超时/断网/5xx/协议错误 → sync UNKNOWN，不改写 native_state。
 *
 * TASK-CMP-STATUS-QUERY-03：新增轻量投影 {@link #getStatus(String)}。默认查询语义**不变**
 * （仍含完整结果核验）；只有显式 {@code view=status} 才走不读 MinIO 的投影。
 *
 * @author ruoyi
 */
@Service
public class CmpQueryService
{
    private static final Logger log = LoggerFactory.getLogger(CmpQueryService.class);

    /**
     * 任务**终态**集合（TASK-CMP-READ-PERFORMANCE-04 §5.1）。
     * 以项目真实枚举取值（native_state）为准：Python 侧终态只有这三个。
     * 终态记录的 status 查询直接投影数据库：不回源 Python、不访问 MinIO。
     */
    private static final java.util.Set<String> TERMINAL_STATES =
            java.util.Collections.unmodifiableSet(new java.util.LinkedHashSet<>(java.util.Arrays.asList(
                    "SUCCEEDED", "FAILED", "CANCELLED")));

    /** 该任务是否已处于终态（只看已持久化的 native_state）。 */
    static boolean isTerminal(CmpParseJob job)
    {
        return job != null && job.getNativeState() != null
                && TERMINAL_STATES.contains(job.getNativeState());
    }

    private final CmpParseJobMapper parseJobMapper;
    private final CmpPythonClient pythonClient;
    private final CmpParseJobService parseJobService;

    public CmpQueryService(CmpParseJobMapper parseJobMapper, CmpPythonClient pythonClient,
                           CmpParseJobService parseJobService)
    {
        this.parseJobMapper = parseJobMapper;
        this.pythonClient = pythonClient;
        this.parseJobService = parseJobService;
    }

    /**
     * A5 查询：有 Python 任务则回源刷新；失败按 §5 落 UNKNOWN 并返回当前记录
     */
    public ParseJobView get(String cmpJobId) throws CmpException
    {
        CmpParseJob job = requireJob(cmpJobId);
        // 终态短路只作用于**状态同步阶段**（§5.1）：任务已结束就不再回源 Python。
        // full 的资产完整核验仍然执行（toView → isResultAvailable），
        // 不能把数据库里的 SUCCEEDED 直接当成"结果可用"。
        if (job.getPythonJobId() == null || isTerminal(job))
        {
            return parseJobService.toView(job);
        }
        try
        {
            PythonJobView view = pythonClient.getParseJob(job.getPythonJobId());
            parseJobService.applySuccess(job, view);
        }
        catch (CmpPythonException e)
        {
            parseJobService.applyUpstreamFailure(job, e);
        }
        return parseJobService.toView(parseJobMapper.selectByCmpJobId(cmpJobId));
    }

    /**
     * 轻量状态查询（TASK-CMP-STATUS-QUERY-03 §3.2，{@code view=status}）。
     *
     * 与 {@link #get(String)} 的差异**仅在于返回投影**：
     * <ul>
     *   <li>沿用同一有界的 Python 状态同步（失败落 UNKNOWN，不改写 native_state）；</li>
     *   <li>**不**调用 {@code CmpParseJobService.toView} → {@code isResultAvailable}，
     *       因此不访问 MinIO、不下载 manifest/structure/资产、不计算 SHA；</li>
     *   <li>返回 {@link ParseJobStatusView}：{@code resultVerification=NOT_CHECKED}，
     *       {@code resultAvailable=false} 只表示"本次未核验"，不代表不可用或失败。</li>
     * </ul>
     * 不新增任何写业务能力：只保留既有"查询同步数据库状态"行为。
     */
    public ParseJobStatusView getStatus(String cmpJobId) throws CmpException
    {
        CmpParseJob job = requireJob(cmpJobId);
        // 终态短路（§5.1）：已结束的任务其状态不会再变，直接读库投影。
        // 即使该记录遗留 syncState=UNKNOWN 也不回源——那是**历史同步信息**，
        // 不代表此刻连接失败；且绝不擅自把它改成 SYNCED（不伪造同步成功）。
        if (isTerminal(job))
        {
            return parseJobService.toStatusView(job, false, null);
        }
        boolean synced = false;
        CmpPythonException syncError = null;
        if (job.getPythonJobId() != null)
        {
            try
            {
                // 轻量 status 回源使用**独立的有界时限**（§5.1）
                PythonJobView view = pythonClient.statusParseJob(job.getPythonJobId());
                parseJobService.applySuccess(job, view);
                synced = true;
            }
            catch (CmpPythonException e)
            {
                parseJobService.applyUpstreamFailure(job, e);
                syncError = e;
            }
        }
        CmpParseJob fresh = parseJobMapper.selectByCmpJobId(cmpJobId);
        if (fresh == null)
        {
            throw CmpException.notFound("PARSE_JOB_NOT_FOUND", "CMP 任务不存在");
        }
        return parseJobService.toStatusView(fresh, synced, syncError);
    }

    /**
     * A6 取消：Python 409 JOB_STATE_CONFLICT → CMP 409 CANCEL_NOT_ALLOWED；
     * 传输层/5xx → UNKNOWN 并向上抛 503
     */
    public ParseJobView cancel(String cmpJobId) throws CmpException
    {
        CmpParseJob job = requireJob(cmpJobId);
        if (job.getPythonJobId() == null)
        {
            throw CmpException.conflict("CANCEL_NOT_ALLOWED", "尚无 Python 任务可取消");
        }
        try
        {
            PythonJobView view = pythonClient.cancelParseJob(job.getPythonJobId());
            parseJobService.applySuccess(job, view);
            return parseJobService.toView(parseJobMapper.selectByCmpJobId(cmpJobId));
        }
        catch (CmpPythonException e)
        {
            if (e.getHttpStatus() == 409)
            {
                throw CmpException.conflict("CANCEL_NOT_ALLOWED", "当前状态不允许取消");
            }
            parseJobService.applyUpstreamFailure(job, e);
            throw new CmpException(503, "UPSTREAM_UNAVAILABLE", "上游取消结果未知，请核对");
        }
    }

    private CmpParseJob requireJob(String cmpJobId) throws CmpException
    {
        CmpParseJob job = parseJobMapper.selectByCmpJobId(cmpJobId);
        if (job == null)
        {
            throw CmpException.notFound("PARSE_JOB_NOT_FOUND", "CMP 任务不存在");
        }
        return job;
    }
}
