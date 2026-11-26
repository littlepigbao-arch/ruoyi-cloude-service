package com.ruoyi.cmp.fakes;

import com.ruoyi.cmp.domain.CmpFillOperation;
import com.ruoyi.cmp.mapper.CmpFillOperationMapper;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/** 内存版填充操作登记（模拟主键唯一与 INSERT IGNORE 语义）。 */
public class FakeCmpFillOperationMapper implements CmpFillOperationMapper
{
    private final Map<String, CmpFillOperation> rows = new LinkedHashMap<>();
    /** 测试辅助：让 insertIfAbsent 连续失败 N 次（模拟"名额被抢又立刻撤销"）。 */
    private int rejectInsertTimes = 0;

    public void setRejectInsert(int times)
    {
        this.rejectInsertTimes = times;
    }

    /** 测试辅助：下次 finish 前把登记删掉（模拟并发清理，UPDATE 将影响 0 行）。 */
    private boolean dropBeforeFinish = false;

    public void setDropBeforeFinish(boolean drop)
    {
        this.dropBeforeFinish = drop;
    }

    /** 测试辅助：下次 finish 前把登记替换为"同一操作号的新登记"（可指定摘要）。 */
    private String reRegisterBeforeFinishSha = null;
    private String lastReRegisteredClaim = null;

    public void setReRegisterBeforeFinish(String requestSha256)
    {
        this.reRegisterBeforeFinishSha = requestSha256;
    }

    public String getLastReRegisteredClaim()
    {
        return lastReRegisteredClaim;
    }

    /** 测试辅助：下次 deleteIfStaleRunning 前把登记改成 DONE（模拟并发结算）。 */
    private boolean settleBeforeDelete = false;

    /** 测试辅助：下次 deleteIfStaleRunning 前把登记替换为"他方已结算、内容不同"的 DONE 记录。 */
    private String replaceDoneBeforeDeleteSha = null;

    public void setReplaceDoneBeforeDelete(String requestSha256)
    {
        this.replaceDoneBeforeDeleteSha = requestSha256;
    }

    public void setSettleBeforeDelete(boolean settle)
    {
        this.settleBeforeDelete = settle;
    }

    /** 测试辅助：让 finish 抛错（模拟回执持久化失败）。 */
    private boolean failFinish = false;

    public void setFailFinish(boolean fail)
    {
        this.failFinish = fail;
    }

    @Override
    public int insertIfAbsent(CmpFillOperation operation)
    {
        if (rejectInsertTimes > 0)
        {
            rejectInsertTimes--;
            return 0;      // 模拟"抢到又被撤销"：调用方随后 select 得 null
        }
        if (rows.containsKey(operation.getOperationId()))
        {
            return 0;
        }
        CmpFillOperation copy = new CmpFillOperation();
        copy.setOperationId(operation.getOperationId());
        copy.setDocumentId(operation.getDocumentId());
        copy.setRequestSha256(operation.getRequestSha256());
        copy.setClaimToken(operation.getClaimToken());
        copy.setState(operation.getState());
        copy.setResultJson(operation.getResultJson());
        copy.setCreatedAt(operation.getCreatedAt());
        copy.setUpdatedAt(operation.getUpdatedAt());
        rows.put(copy.getOperationId(), copy);
        return 1;
    }

    @Override
    public CmpFillOperation selectByOperationId(String operationId)
    {
        CmpFillOperation row = rows.get(operationId);
        if (row == null)
        {
            return null;
        }
        CmpFillOperation copy = new CmpFillOperation();
        copy.setOperationId(row.getOperationId());
        copy.setDocumentId(row.getDocumentId());
        copy.setRequestSha256(row.getRequestSha256());
        copy.setClaimToken(row.getClaimToken());
        copy.setState(row.getState());
        copy.setResultJson(row.getResultJson());
        copy.setCreatedAt(row.getCreatedAt());
        copy.setUpdatedAt(row.getUpdatedAt());
        return copy;
    }

    @Override
    public int deleteIfClaimed(String operationId, String claimToken)
    {
        CmpFillOperation row = rows.get(operationId);
        if (row == null || !CmpFillOperation.STATE_RUNNING.equals(row.getState())
                || row.getClaimToken() == null || !row.getClaimToken().equals(claimToken))
        {
            return 0;
        }
        rows.remove(operationId);
        return 1;
    }

    /** 条件结算：同 operationId + 同摘要 + 仍 RUNNING 才影响 1 行，否则 0（与真实 SQL 同语义）。 */
    @Override
    public int finish(String operationId, String claimToken, String resultJson, Date updatedAt)
    {
        if (failFinish)
        {
            throw new IllegalStateException("模拟回执持久化失败");
        }
        if (reRegisterBeforeFinishSha != null)
        {
            // 模拟"同 operationId 被重新登记"：旧登记被替换为新登记（新 claimToken，RUNNING）
            String sha = reRegisterBeforeFinishSha;
            reRegisterBeforeFinishSha = null;
            CmpFillOperation fresh = new CmpFillOperation();
            fresh.setOperationId(operationId);
            fresh.setDocumentId(rows.containsKey(operationId) ? rows.get(operationId).getDocumentId() : "DOC");
            fresh.setRequestSha256(sha);
            fresh.setClaimToken("claim-new-" + System.nanoTime());
            fresh.setState(CmpFillOperation.STATE_RUNNING);
            fresh.setCreatedAt(new Date());
            fresh.setUpdatedAt(new Date());
            rows.put(operationId, fresh);
            lastReRegisteredClaim = fresh.getClaimToken();
            return 0;
        }
        if (dropBeforeFinish)
        {
            dropBeforeFinish = false;
            rows.remove(operationId);
            return 0;
        }
        CmpFillOperation row = rows.get(operationId);
        if (row == null || !CmpFillOperation.STATE_RUNNING.equals(row.getState())
                || row.getClaimToken() == null || !row.getClaimToken().equals(claimToken))
        {
            return 0;
        }
        row.setResultJson(resultJson);
        row.setState(CmpFillOperation.STATE_DONE);
        row.setUpdatedAt(updatedAt);
        return 1;
    }

    /** 条件删除：仅当仍 RUNNING、摘要一致、updated_at 未被改写时删除。 */
    @Override
    public int deleteIfStaleRunning(String operationId, String claimToken, Date observedUpdatedAt)
    {
        if (replaceDoneBeforeDeleteSha != null)
        {
            String sha = replaceDoneBeforeDeleteSha;
            replaceDoneBeforeDeleteSha = null;
            CmpFillOperation done = new CmpFillOperation();
            done.setOperationId(operationId);
            done.setDocumentId(rows.containsKey(operationId) ? rows.get(operationId).getDocumentId() : "DOC");
            done.setRequestSha256(sha);
            done.setClaimToken("claim-other-done");
            done.setState(CmpFillOperation.STATE_DONE);
            done.setResultJson("{\"committed\":true,\"items\":[],\"operationId\":\"" + operationId + "\"}");
            done.setCreatedAt(new Date());
            done.setUpdatedAt(new Date());
            rows.put(operationId, done);
        }
        if (settleBeforeDelete)
        {
            settleBeforeDelete = false;
            CmpFillOperation settled = rows.get(operationId);
            if (settled != null)
            {
                settled.setState(CmpFillOperation.STATE_DONE);
                settled.setResultJson("{\"committed\":true,\"items\":[],\"operationId\":\""
                        + operationId + "\"}");
            }
        }
        CmpFillOperation row = rows.get(operationId);
        if (row == null
                || !CmpFillOperation.STATE_RUNNING.equals(row.getState())
                || row.getClaimToken() == null || !row.getClaimToken().equals(claimToken)
                || row.getUpdatedAt() == null
                || observedUpdatedAt == null
                || row.getUpdatedAt().getTime() != observedUpdatedAt.getTime())
        {
            return 0;
        }
        rows.remove(operationId);
        return 1;
    }

    /** 测试辅助：把已存回执改成损坏内容（模拟回执不可解析）。 */
    public void corruptResult(String operationId, String brokenJson)
    {
        CmpFillOperation row = rows.get(operationId);
        if (row != null)
        {
            row.setResultJson(brokenJson);
        }
    }

    /** 测试辅助：把某次登记的更新时间往前挪（模拟"完成已久"或"卡住"）。 */
    public void ageOperation(String operationId, long millis)
    {
        CmpFillOperation row = rows.get(operationId);
        if (row != null)
        {
            row.setUpdatedAt(new Date(System.currentTimeMillis() - millis));
        }
    }

    public int count()
    {
        return rows.size();
    }
}
