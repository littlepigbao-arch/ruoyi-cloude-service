package com.ruoyi.cmp.fakes;

import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.mapper.CmpParseJobMapper;
import org.apache.ibatis.annotations.Param;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 内存版任务 Mapper（测试用，无 DB）；记录 updateSyncUnknown 调用次数
 */
public class FakeCmpParseJobMapper implements CmpParseJobMapper
{
    private final Map<Long, CmpParseJob> byId = new LinkedHashMap<>();
    private final AtomicLong idGen = new AtomicLong(0);
    public int updateSyncUnknownCalls = 0;

    @Override
    public int insert(CmpParseJob job)
    {
        job.setId(idGen.incrementAndGet());
        byId.put(job.getId(), copy(job));
        return 1;
    }

    @Override
    public CmpParseJob selectByIdempotencyKey(@Param("idempotencyKey") String idempotencyKey)
    {
        for (CmpParseJob job : byId.values())
        {
            if (job.getIdempotencyKey().equals(idempotencyKey))
            {
                return copy(job);
            }
        }
        return null;
    }

    @Override
    public CmpParseJob selectByCmpJobId(@Param("cmpJobId") String cmpJobId)
    {
        for (CmpParseJob job : byId.values())
        {
            if (job.getCmpJobId().equals(cmpJobId))
            {
                return copy(job);
            }
        }
        return null;
    }

    @Override
    public CmpParseJob selectLatestByDocumentId(@Param("documentId") String documentId)
    {
        List<CmpParseJob> all = new ArrayList<>();
        for (CmpParseJob job : byId.values())
        {
            if (job.getDocumentId().equals(documentId))
            {
                all.add(job);
            }
        }
        if (all.isEmpty())
        {
            return null;
        }
        all.sort(Comparator.comparing(CmpParseJob::getCreatedAt).reversed());
        return copy(all.get(0));
    }

    @Override
    public CmpParseJob selectByPythonJobId(@Param("pythonJobId") String pythonJobId)
    {
        List<CmpParseJob> all = new ArrayList<>();
        for (CmpParseJob job : byId.values())
        {
            if (pythonJobId.equals(job.getPythonJobId()))
            {
                all.add(job);
            }
        }
        if (all.isEmpty())
        {
            return null;
        }
        all.sort(Comparator.comparing(CmpParseJob::getCreatedAt).reversed());
        return copy(all.get(0));
    }

    @Override
    public int updateSyncResult(CmpParseJob job)
    {
        for (Map.Entry<Long, CmpParseJob> entry : byId.entrySet())
        {
            if (entry.getValue().getCmpJobId().equals(job.getCmpJobId()))
            {
                byId.put(entry.getKey(), copy(job));
                return 1;
            }
        }
        return 0;
    }

    @Override
    public int updateSyncUnknown(@Param("cmpJobId") String cmpJobId,
                                 @Param("errorCode") String errorCode,
                                 @Param("errorMessage") String errorMessage)
    {
        updateSyncUnknownCalls++;
        for (Map.Entry<Long, CmpParseJob> entry : byId.entrySet())
        {
            CmpParseJob job = entry.getValue();
            // R2 整改：假 Mapper 原先复制了生产 SQL 的错误过滤（!= 'SYNCED'），
            // 导致"已同步后断网"的反例永远测不出来。假实现必须与修复后的 SQL 同语义。
            if (job.getCmpJobId().equals(cmpJobId))
            {
                job.setSyncState("UNKNOWN");
                job.setErrorCode(errorCode);
                job.setErrorMessage(errorMessage);
                return 1;
            }
        }
        return 0;
    }

    public int count()
    {
        return byId.size();
    }

    private static CmpParseJob copy(CmpParseJob src)
    {
        CmpParseJob dst = new CmpParseJob();
        dst.setId(src.getId());
        dst.setCmpJobId(src.getCmpJobId());
        dst.setDocumentId(src.getDocumentId());
        dst.setParseOptionsJson(src.getParseOptionsJson());
        dst.setOptionsSha256(src.getOptionsSha256());
        dst.setIdempotencyKey(src.getIdempotencyKey());
        dst.setPythonJobId(src.getPythonJobId());
        dst.setNativeState(src.getNativeState());
        dst.setSyncState(src.getSyncState());
        dst.setResultManifestKey(src.getResultManifestKey());
        dst.setResultManifestSha256(src.getResultManifestSha256());
        dst.setResultRefJobId(src.getResultRefJobId());
        dst.setResultRefAttemptNo(src.getResultRefAttemptNo());
        dst.setErrorCode(src.getErrorCode());
        dst.setErrorMessage(src.getErrorMessage());
        dst.setCreatedAt(src.getCreatedAt());
        dst.setUpdatedAt(src.getUpdatedAt());
        return dst;
    }

    /** 测试辅助：返回全部记录快照（复核回归需要按文档反查 CMP 记录）。 */
    public java.util.List<CmpParseJob> all()
    {
        return new java.util.ArrayList<>(byId.values());
    }

    /** 批量查询调用次数（验证列表摘要不产生 N+1）。 */
    public int batchCalls = 0;

    /** 每文档最新一条任务（列表摘要用）：内存版按 created_at 降序取首条。 */
    @Override
    public List<CmpParseJob> selectLatestByDocumentIds(@Param("documentIds") List<String> documentIds)
    {
        batchCalls++;
        List<CmpParseJob> out = new ArrayList<>();
        if (documentIds == null)
        {
            return out;
        }
        for (String docId : documentIds)
        {
            CmpParseJob best = null;
            for (CmpParseJob job : byId.values())
            {
                if (!docId.equals(job.getDocumentId()))
                {
                    continue;
                }
                if (best == null || isNewer(job, best))
                {
                    best = job;
                }
            }
            if (best != null)
            {
                out.add(copy(best));
            }
        }
        return out;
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

    /** 测试辅助：按 manifest 摘要查任务（历史资产定位）。 */
    @Override
    public CmpParseJob selectByManifestSha(@Param("manifestSha256") String manifestSha256)
    {
        if (manifestSha256 == null)
        {
            return null;
        }
        CmpParseJob found = null;
        for (CmpParseJob job : byId.values())
        {
            if (manifestSha256.equals(job.getResultManifestSha256()))
            {
                found = job;
            }
        }
        return found;
    }
}
