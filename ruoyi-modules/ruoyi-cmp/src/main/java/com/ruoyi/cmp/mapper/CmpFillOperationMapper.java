package com.ruoyi.cmp.mapper;

import com.ruoyi.cmp.domain.CmpFillOperation;
import org.apache.ibatis.annotations.Param;

/**
 * 填充批量操作登记 Mapper（FW04）：`operationId` 即幂等键。
 *
 * @author ruoyi
 */
public interface CmpFillOperationMapper
{
    /**
     * 登记操作（`INSERT IGNORE` 语义）：返回 1 表示本次成功占用该 operationId，
     * 返回 0 表示已存在（重复提交/并发同 ID）——由服务层据此区分"新操作"与"重放"。
     */
    int insertIfAbsent(CmpFillOperation operation);

    CmpFillOperation selectByOperationId(@Param("operationId") String operationId);

    /**
     * **有条件**撤销"卡住的 RUNNING"：仅当登记仍是本次读到的那一条（同 operationId、
     * 同请求摘要、仍为 RUNNING、updated_at 未被他人改写）才删除。
     *
     * <p>无条件删除会误删两类记录：并发已结算的（DONE）与他方重新登记的。
     * 返回 0 表示条件不成立，调用方必须**重新读取**登记再决定，而不是当作已清理。</p>
     */
    int deleteIfStaleRunning(@Param("operationId") String operationId,
                             @Param("claimToken") String claimToken,
                             @Param("observedUpdatedAt") java.util.Date observedUpdatedAt);

    /**
     * **有条件**撤销本次持有的登记（异常清理用）：仅当 operationId + claimToken 匹配且仍 RUNNING。
     *
     * <p>不能按 operationId 无条件删除：旧请求失败后若直接删，会把他人重新登记的记录一起删掉，
     * 让新请求的回执凭空消失。返回 0 表示登记已不是本次持有，调用方不得再动它。</p>
     */
    int deleteIfClaimed(@Param("operationId") String operationId,
                        @Param("claimToken") String claimToken);

    /**
     * 把**本次持有的 RUNNING 登记**置为 DONE 并写入逐项回执。
     *
     * <p>条件：同 operationId、同 **claimToken**（本次登记标识）、且仍为 RUNNING——
     * 保证只有本次持有者能结算；请求摘要只能标识内容，区分不了"同内容的两次登记"。**调用方必须校验返回行数恰为 1**，否则事务回滚：
     * 0 行说明登记已被删除/被他人改写，此时若照常提交就会出现
     * "正式值已写入、回执却不存在"（重发拿不到结果）。</p>
     */
    int finish(@Param("operationId") String operationId,
               @Param("claimToken") String claimToken,
               @Param("resultJson") String resultJson,
               @Param("updatedAt") java.util.Date updatedAt);
}
