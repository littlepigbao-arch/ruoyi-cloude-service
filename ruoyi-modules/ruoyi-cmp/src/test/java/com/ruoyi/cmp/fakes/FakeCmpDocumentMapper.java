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
}
