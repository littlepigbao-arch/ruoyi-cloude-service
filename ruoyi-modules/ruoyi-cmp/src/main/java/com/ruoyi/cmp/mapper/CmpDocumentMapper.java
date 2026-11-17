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
     * 按业务文档ID锁定行（SELECT ... FOR UPDATE），供版本分配事务串行化。
     *
     * §4.4：首期用数据库行锁在多实例下保证版本递增正确；不得用进程内 synchronized 冒充。
     * 必须在事务内调用。
     */
    CmpDocument selectByDocumentIdForUpdate(@Param("documentId") String documentId);

    /**
     * 分页查询（按创建时间倒序）
     */
    List<CmpDocument> selectPage(@Param("offset") int offset, @Param("limit") int limit);

    /**
     * 总数
     */
    long countAll();
}
