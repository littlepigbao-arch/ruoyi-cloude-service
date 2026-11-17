package com.ruoyi.cmp.fakes;

import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.mapper.CmpDocumentMapper;
import org.apache.ibatis.annotations.Param;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 内存版文档 Mapper（测试用，无 DB）
 */
public class FakeCmpDocumentMapper implements CmpDocumentMapper
{
    /** 加锁查询调用次数（测试断言用）。 */
    public int forUpdateCalls = 0;

    private final Map<String, CmpDocument> byDocumentId = new LinkedHashMap<>();
    private final AtomicLong idGen = new AtomicLong(0);

    @Override
    public int insert(CmpDocument document)
    {
        document.setId(idGen.incrementAndGet());
        byDocumentId.put(document.getDocumentId(), document);
        return 1;
    }

    @Override
    public CmpDocument selectByDocumentId(@Param("documentId") String documentId)
    {
        return byDocumentId.get(documentId);
    }

    @Override
    public List<CmpDocument> selectPage(@Param("offset") int offset, @Param("limit") int limit)
    {
        List<CmpDocument> all = new ArrayList<>(byDocumentId.values());
        all.sort(Comparator.comparing(CmpDocument::getCreatedAt).reversed());
        int from = Math.min(offset, all.size());
        int to = Math.min(from + limit, all.size());
        return new ArrayList<>(all.subList(from, to));
    }

    @Override
    public long countAll()
    {
        return byDocumentId.size();
    }

    /** 测试替身无数据库锁语义：返回同一行即可（并发由真实 MySQL 用例覆盖）。 */
    @Override
    public CmpDocument selectByDocumentIdForUpdate(@Param("documentId") String documentId)
    {
        // 计数：用于断言写路径确实走了加锁查询（复核 P1-1 回归）
        forUpdateCalls++;
        return selectByDocumentId(documentId);
    }
}
