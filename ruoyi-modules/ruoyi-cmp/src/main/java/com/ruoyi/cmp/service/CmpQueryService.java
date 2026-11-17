package com.ruoyi.cmp.service;

import com.ruoyi.cmp.domain.CmpParseJob;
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
 * @author ruoyi
 */
@Service
public class CmpQueryService
{
    private static final Logger log = LoggerFactory.getLogger(CmpQueryService.class);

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
        if (job.getPythonJobId() == null)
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
