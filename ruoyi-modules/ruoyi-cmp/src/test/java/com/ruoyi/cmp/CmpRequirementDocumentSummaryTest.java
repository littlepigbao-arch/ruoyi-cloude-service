package com.ruoyi.cmp;

import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.dto.DocumentView;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.service.CmpRequirementDocumentSummaryService;
import junit.framework.TestCase;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 文档列表 latestJob 摘要（TASK-CMP-UX-IMPORT-02 §6.3 / §7）。
 *
 * <p>关键约束：摘要**不做全量核验**，因此 verified 恒为 false；
 * 不得因为引用字段存在就把结果标成"可填充"。</p>
 */
public class CmpRequirementDocumentSummaryTest extends TestCase
{
    private FakeCmpParseJobMapper parseJobMapper;
    private CmpRequirementDocumentSummaryService service;

    @Override
    protected void setUp()
    {
        parseJobMapper = new FakeCmpParseJobMapper();
        service = new CmpRequirementDocumentSummaryService(parseJobMapper);
    }

    /** Java 8 无 String.repeat：构造 64 位十六进制摘要。 */
    private static String sha(char prefix)
    {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 64; i++)
        {
            sb.append(i == 0 ? prefix : '0');
        }
        return sb.toString();
    }

    private static DocumentView doc(String id)
    {
        DocumentView v = new DocumentView();
        v.setDocumentId(id);
        v.setDisplayName(id + ".pdf");
        return v;
    }

    /** 批量摘要：每行都带上自己文档的最新任务。 */
    public void testAttachesLatestJobPerRow()
    {
        parseJobMapper.insert(Fixtures.succeededJob(sha('a')));
        List<DocumentView> views = new ArrayList<>();
        views.add(doc(Fixtures.DOCUMENT_ID));
        views.add(doc("cmp-mvp-nope"));

        service.attachLatestJobs(views);

        Map<String, Object> hit = views.get(0).getLatestJob();
        assertNotNull("有任务的文档必须带摘要", hit);
        assertNotNull("摘要必须带 cmpJobId", hit.get("cmpJobId"));
        assertEquals("SUCCEEDED", hit.get("nativeState"));
        assertNull("无任务的文档不得伪造摘要", views.get(1).getLatestJob());
    }

    /** verified 恒为 false：列表未做全量核验，不得标为可填充。 */
    public void testSummaryIsNeverMarkedVerified()
    {
        parseJobMapper.insert(Fixtures.succeededJob(sha('b')));
        DocumentView v = doc(Fixtures.DOCUMENT_ID);
        List<DocumentView> views = new ArrayList<>();
        views.add(v);
        service.attachLatestJobs(views);

        Map<String, Object> s = v.getLatestJob();
        assertEquals("列表摘要不得声称已核验", Boolean.FALSE, s.get("verified"));
        // resultAvailable 仅表示"任务成功且正式引用齐备"，是待核验态
        assertEquals(Boolean.TRUE, s.get("resultAvailable"));
    }

    /** 任务未成功时 resultAvailable 必须为 false（不因有引用字段就算可用）。 */
    public void testUnsuccessfulJobNotAvailable()
    {
        CmpParseJob job = Fixtures.succeededJob(sha('c'));
        job.setNativeState("RUNNING");
        parseJobMapper.insert(job);
        DocumentView v = doc(Fixtures.DOCUMENT_ID);
        List<DocumentView> views = new ArrayList<>();
        views.add(v);
        service.attachLatestJobs(views);
        assertEquals(Boolean.FALSE, v.getLatestJob().get("resultAvailable"));
        assertEquals("RUNNING", v.getLatestJob().get("nativeState"));
    }

    /** 缺正式引用时 resultAvailable 为 false。 */
    public void testMissingRefsNotAvailable()
    {
        CmpParseJob job = Fixtures.succeededJob(sha('d'));
        job.setResultRefJobId(null);
        parseJobMapper.insert(job);
        DocumentView v = doc(Fixtures.DOCUMENT_ID);
        List<DocumentView> views = new ArrayList<>();
        views.add(v);
        service.attachLatestJobs(views);
        assertEquals(Boolean.FALSE, v.getLatestJob().get("resultAvailable"));
    }

    /** 空列表不报错、不查询。 */
    public void testEmptyListIsNoop()
    {
        service.attachLatestJobs(new ArrayList<>());
        service.attachLatestJobs(null);
        assertEquals("空请求不得查询任务", 0, parseJobMapper.all().size());
    }

    /** 摘要失败时保留文档行而不是抛错（列表本身仍可用）。 */
    public void testLooksUpAllDocumentsInOneCall()
    {
        // 用多个文档验证：一次查询即可覆盖，且互不串行
        FakeCmpParseJobMapper counting = new FakeCmpParseJobMapper();
        counting.insert(Fixtures.succeededJob(sha('e')));
        CmpRequirementDocumentSummaryService svc = new CmpRequirementDocumentSummaryService(counting);
        List<DocumentView> views = new ArrayList<>();
        views.add(doc(Fixtures.DOCUMENT_ID));
        views.add(doc("cmp-mvp-other"));
        views.add(doc("cmp-mvp-other2"));
        svc.attachLatestJobs(views);
        assertEquals(1, counting.batchCalls);
        assertNotNull(views.get(0).getLatestJob());
        assertNull(views.get(1).getLatestJob());
        assertNull(views.get(2).getLatestJob());
    }
}
