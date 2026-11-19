package com.ruoyi.cmp.mapper;

import com.ruoyi.cmp.domain.CmpParseJob;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * CMP 解析任务 Mapper
 *
 * @author ruoyi
 */
public interface CmpParseJobMapper
{
    /**
     * 新增 CMP 任务记录
     */
    int insert(CmpParseJob job);

    /**
     * 按幂等键查询（同键重放判据）
     */
    CmpParseJob selectByIdempotencyKey(@Param("idempotencyKey") String idempotencyKey);

    /**
     * 按 CMP 任务ID查询
     */
    CmpParseJob selectByCmpJobId(@Param("cmpJobId") String cmpJobId);

    /**
     * 按文档取最新一条任务（A3 latestJob）
     */
    CmpParseJob selectLatestByDocumentId(@Param("documentId") String documentId);

    /**
     * 按 Python jobId 查询（resultId 指定场景）
     */
    CmpParseJob selectByPythonJobId(@Param("pythonJobId") String pythonJobId);

    /**
     * 更新同步结果字段（python 调用成功后）
     */
    int updateSyncResult(CmpParseJob job);

    /**
     * 更新为 UNKNOWN（超时/断网/5xx/协议错误；不改写 native_state）
     */
    int updateSyncUnknown(@Param("cmpJobId") String cmpJobId,
                          @Param("errorCode") String errorCode,
                          @Param("errorMessage") String errorMessage);

    /**
     * 按保存值的 manifest 摘要定位任务（历史资产回查用）。
     *
     * 只接受服务端保存的 SHA-256（不是前端传入），用于精确回到该版本 resultRef。
     */
    CmpParseJob selectByManifestSha(@Param("manifestSha256") String manifestSha256);

    /**
     * 批量取多个文档的**最新一条**任务（TASK-CMP-UX-IMPORT-02 §6.3 列表摘要）。
     *
     * 一次 IN 查询完成，禁止在列表循环里逐行调用本方法或含结果核验的 toView，
     * 避免 N+1 与全资产下载。调用方须限制 documentIds 数量（≤ 每页行数）。
     */
    List<CmpParseJob> selectLatestByDocumentIds(@Param("documentIds") List<String> documentIds);
}
