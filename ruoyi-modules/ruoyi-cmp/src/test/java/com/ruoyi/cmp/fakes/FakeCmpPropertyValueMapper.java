package com.ruoyi.cmp.fakes;

import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.mapper.CmpPropertyValueMapper;
import org.apache.ibatis.annotations.Param;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 内存版属性值 Mapper（追加式，旧行保留）
 */
public class FakeCmpPropertyValueMapper implements CmpPropertyValueMapper
{
    private final List<CmpPropertyValue> rows = new ArrayList<>();
    private final AtomicLong idGen = new AtomicLong(0);

    @Override
    public int insert(CmpPropertyValue value)
    {
        value.setId(idGen.incrementAndGet());
        rows.add(copy(value));
        return 1;
    }

    @Override
    public Integer selectMaxVersion(@Param("businessObjectId") String businessObjectId,
                                    @Param("propertyId") String propertyId)
    {
        int max = 0;
        for (CmpPropertyValue row : rows)
        {
            if (businessObjectId.equals(row.getBusinessObjectId()) && propertyId.equals(row.getPropertyId()))
            {
                max = Math.max(max, row.getVersionNo());
            }
        }
        return max;
    }

    @Override
    public CmpPropertyValue selectByVersion(@Param("businessObjectId") String businessObjectId,
                                            @Param("propertyId") String propertyId,
                                            @Param("versionNo") int versionNo)
    {
        for (CmpPropertyValue row : rows)
        {
            if (businessObjectId.equals(row.getBusinessObjectId()) && propertyId.equals(row.getPropertyId())
                    && row.getVersionNo() == versionNo)
            {
                return copy(row);
            }
        }
        return null;
    }

    @Override
    public List<CmpPropertyValue> selectVersions(@Param("businessObjectId") String businessObjectId,
                                                 @Param("propertyId") String propertyId)
    {
        List<CmpPropertyValue> out = new ArrayList<>();
        for (CmpPropertyValue row : rows)
        {
            if (businessObjectId.equals(row.getBusinessObjectId()) && propertyId.equals(row.getPropertyId()))
            {
                out.add(copy(row));
            }
        }
        out.sort(Comparator.comparingInt(CmpPropertyValue::getVersionNo).reversed());
        return out;
    }

    /** 测试探针：所有行（含旧版本） */
    public List<CmpPropertyValue> allRows()
    {
        List<CmpPropertyValue> out = new ArrayList<>();
        for (CmpPropertyValue row : rows)
        {
            out.add(copy(row));
        }
        return out;
    }

    private static CmpPropertyValue copy(CmpPropertyValue src)
    {
        CmpPropertyValue dst = new CmpPropertyValue();
        dst.setId(src.getId());
        dst.setBusinessObjectId(src.getBusinessObjectId());
        dst.setPropertyId(src.getPropertyId());
        dst.setDocumentId(src.getDocumentId());
        dst.setResultRefJobId(src.getResultRefJobId());
        dst.setResultRefAttemptNo(src.getResultRefAttemptNo());
        dst.setManifestSha256(src.getManifestSha256());
        dst.setSectionIdsJson(src.getSectionIdsJson());
        dst.setIncludeDescendants(src.getIncludeDescendants());
        dst.setValueJson(src.getValueJson());
        dst.setValueSha256(src.getValueSha256());
        dst.setVersionNo(src.getVersionNo());
        dst.setCleared(src.getCleared());
        dst.setCreatedAt(src.getCreatedAt());
        return dst;
    }

    /** 测试辅助：快照（用于模拟事务回滚——替身没有真实事务）。 */
    public List<CmpPropertyValue> snapshot()
    {
        List<CmpPropertyValue> out = new ArrayList<>();
        for (CmpPropertyValue row : rows)
        {
            out.add(copy(row));
        }
        return out;
    }

    /** 测试辅助：恢复到快照（模拟 `@Transactional` 回滚）。 */
    public void restore(List<CmpPropertyValue> snapshot)
    {
        rows.clear();
        for (CmpPropertyValue row : snapshot)
        {
            rows.add(copy(row));
        }
    }

    /** 测试辅助：当前行数。 */
    public int count()
    {
        return rows.size();
    }

    /** 测试辅助：按主键精确读取。 */
    @Override
    public CmpPropertyValue selectById(@Param("id") Long id)
    {
        if (id == null)
        {
            return null;
        }
        for (CmpPropertyValue row : rows)
        {
            if (id.equals(row.getId()))
            {
                return copy(row);
            }
        }
        return null;
    }

    /** 测试辅助：按文档列出全部版本行（概览一次汇总）。 */
    @Override
    public List<CmpPropertyValue> selectVersionsByDocumentId(@Param("documentId") String documentId)
    {
        List<CmpPropertyValue> out = new ArrayList<>();
        for (CmpPropertyValue row : rows)
        {
            if (documentId != null && documentId.equals(row.getDocumentId()))
            {
                out.add(copy(row));
            }
        }
        return out;
    }
}
