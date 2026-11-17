package com.ruoyi.cmp.mapper;

import com.ruoyi.cmp.domain.CmpDocument;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * CMP 文档 Mapper
 *
 * @author ruoyi
 */
public interface CmpDocumentMapper
{
    /**
     * 新增文档记录
     */
    int insert(CmpDocument document);

    /**
     * 按业务文档ID查询
     */
    CmpDocument selectByDocumentId(@Param("documentId") String documentId);

    /**
     * 分页查询（按创建时间倒序）
     */
    List<CmpDocument> selectPage(@Param("offset") int offset, @Param("limit") int limit);

    /**
     * 总数
     */
    long countAll();
}
