package com.ruoyi.cmp.mapper;

import com.ruoyi.cmp.domain.CmpPropertyValue;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * CMP 属性值 Mapper
 *
 * @author ruoyi
 */
public interface CmpPropertyValueMapper
{
    /**
     * 追加新版本（旧行保留，不更新）
     */
    int insert(CmpPropertyValue value);

    /**
     * 当前最大版本号（无记录返回 null）
     */
    Integer selectMaxVersion(@Param("businessObjectId") String businessObjectId,
                             @Param("propertyId") String propertyId);

    /**
     * 按版本查询单条
     */
    CmpPropertyValue selectByVersion(@Param("businessObjectId") String businessObjectId,
                                     @Param("propertyId") String propertyId,
                                     @Param("versionNo") int versionNo);

    /**
     * 按 (businessObjectId, propertyId) 降序查询全部版本（B3）
     */
    List<CmpPropertyValue> selectVersions(@Param("businessObjectId") String businessObjectId,
                                          @Param("propertyId") String propertyId);
}
