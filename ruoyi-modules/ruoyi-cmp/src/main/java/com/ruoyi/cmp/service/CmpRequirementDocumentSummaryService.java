package com.ruoyi.cmp.service;

import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.dto.DocumentView;
import com.ruoyi.cmp.mapper.CmpParseJobMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文档列表最新任务摘要（TASK-CMP-UX-IMPORT-02 §6.3 / §7）。
 *
 * <p>列表用**批量数据库查询**补齐每行的解析状态，禁止在循环里逐行调用 Python、
 * 访问 MinIO，或调用含 {@code isResultAvailable()} 的 {@code CmpParseJobService.toView()}
 * ——那会对每行执行一次全资产核验，造成 N+1 与下载风暴。</p>
 *
 * <p><b>诚实性约束</b>：本摘要**不做全量核验**，因此 {@code verified} 恒为 {@code false}，
 * {@code resultAvailable} 仅表示"任务已成功且正式引用齐备"这一**待核验**状态，
 * 前端必须显示"待核验"，不得据此把结果标成可填充。</p>
 *
 * @author ruoyi
 */
@Service
public class CmpRequirementDocumentSummaryService
{
    private static final Logger log = LoggerFactory.getLogger(CmpRequirementDocumentSummaryService.class);

    /** 列表摘要在当前页一次 IN 查询的上限（与分页 pageSize 上限一致）。 */
    public static final int MAX_SUMMARY_BATCH = 200;

    private final CmpParseJobMapper parseJobMapper;

    public CmpRequirementDocumentSummaryService(CmpParseJobMapper parseJobMapper)
    {
        this.parseJobMapper = parseJobMapper;
    }

    /**
     * 给当前页文档补 latestJob 摘要（一次批量查询）。
     *
     * @param views 当前页已生成的文档视图；为空时直接返回
     */
    public void attachLatestJobs(List<DocumentView> views)
    {
        if (views == null || views.isEmpty())
        {
            return;
        }
        if (views.size() > MAX_SUMMARY_BATCH)
        {
            // 防御：调用方应已按分页限制；超限时不清空摘要，只记录并跳过（不静默伪造）
            log.warn("CMP 列表摘要批量超过上限，跳过附加 views={} 上限={}", views.size(), MAX_SUMMARY_BATCH);
            return;
        }
        List<String> documentIds = new java.util.ArrayList<>(views.size());
        for (DocumentView v : views)
        {
            documentIds.add(v.getDocumentId());
        }
        List<CmpParseJob> jobs;
        try
        {
            jobs = parseJobMapper.selectLatestByDocumentIds(documentIds);
        }
        catch (RuntimeException e)
        {
            // 摘要失败不影响列表本身：保留文档行，不伪造任务状态
            log.warn("CMP 列表摘要查询失败，本次不附加解析状态 docs={}", documentIds.size(), e);
            return;
        }
        Map<String, CmpParseJob> latest = new HashMap<>();
        for (CmpParseJob job : jobs)
        {
            CmpParseJob current = latest.get(job.getDocumentId());
            if (current == null || isNewer(job, current))
            {
                latest.put(job.getDocumentId(), job);
            }
        }
        for (DocumentView v : views)
        {
            v.setLatestJob(summaryOf(latest.get(v.getDocumentId())));
        }
    }

    /** 单文档摘要（详情/单行场景也可复用）。 */
    public Map<String, Object> summaryOf(CmpParseJob job)
    {
        if (job == null)
        {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cmpJobId", job.getCmpJobId());
        m.put("nativeState", job.getNativeState());
        m.put("syncState", job.getSyncState());
        // 仅表示"任务成功且正式引用齐备"，**未做**字节/资产核验
        m.put("resultAvailable", hasFormalRefs(job) && "SUCCEEDED".equals(job.getNativeState()));
        m.put("verified", Boolean.FALSE);
        m.put("errorCode", job.getErrorCode());
        m.put("errorMessage", job.getErrorMessage());
        m.put("createdAt", job.getCreatedAt() == null ? null : job.getCreatedAt().toInstant().toString());
        m.put("updatedAt", job.getUpdatedAt() == null ? null : job.getUpdatedAt().toInstant().toString());
        return m;
    }

    private static boolean hasFormalRefs(CmpParseJob job)
    {
        return job.getResultRefJobId() != null
                && job.getResultRefAttemptNo() != null
                && job.getResultManifestKey() != null
                && job.getResultManifestSha256() != null;
    }

    private static boolean isNewer(CmpParseJob a, CmpParseJob b)
    {
        if (a.getCreatedAt() != null && b.getCreatedAt() != null)
        {
            int cmp = a.getCreatedAt().compareTo(b.getCreatedAt());
            if (cmp != 0)
            {
                return cmp > 0;
            }
        }
        return a.getId() != null && b.getId() != null && a.getId() > b.getId();
    }
}
