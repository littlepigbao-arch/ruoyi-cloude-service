package com.ruoyi.cmp.fakes;

import com.ruoyi.cmp.python.CmpPythonClient;
import com.ruoyi.cmp.python.CmpPythonException;
import com.ruoyi.cmp.python.PythonJobView;

import java.util.ArrayDeque;
import java.util.Queue;

/**
 * 脚本化假 Python 客户端：按序返回预设结果或抛预设异常
 */
public class FakePythonClient implements CmpPythonClient
{
    private final Queue<Object> script = new ArrayDeque<>();

    public FakePythonClient thenReturn(PythonJobView view)
    {
        script.add(view);
        return this;
    }

    public FakePythonClient thenThrow(CmpPythonException e)
    {
        script.add(e);
        return this;
    }

    private Object next()
    {
        Object item = script.poll();
        if (item == null)
        {
            throw new IllegalStateException("FakePythonClient 脚本已耗尽");
        }
        return item;
    }

    @Override
    public PythonJobView createParseJob(String idempotencyKey, String bodyJson) throws CmpPythonException
    {
        Object item = next();
        if (item instanceof CmpPythonException)
        {
            throw (CmpPythonException) item;
        }
        return (PythonJobView) item;
    }

    @Override
    public PythonJobView getParseJob(String jobId) throws CmpPythonException
    {
        Object item = next();
        if (item instanceof CmpPythonException)
        {
            throw (CmpPythonException) item;
        }
        return (PythonJobView) item;
    }

    @Override
    public PythonJobView cancelParseJob(String jobId) throws CmpPythonException
    {
        Object item = next();
        if (item instanceof CmpPythonException)
        {
            throw (CmpPythonException) item;
        }
        return (PythonJobView) item;
    }

    /** 便捷构造：成功视图 */
    public static PythonJobView view(String jobId, String state, String documentId)
    {
        PythonJobView view = new PythonJobView();
        view.setJobId(jobId);
        view.setState(state);
        view.setDocumentId(documentId);
        view.setAttemptNo(1);
        return view;
    }

    /** 便捷构造：SUCCEEDED + 正式结果引用 */
    public static PythonJobView succeeded(String jobId, String documentId, String manifestKey, String manifestSha)
    {
        PythonJobView view = view(jobId, "SUCCEEDED", documentId);
        PythonJobView.JobResultRef ref = new PythonJobView.JobResultRef();
        ref.setJobId(jobId);
        ref.setAttemptNo(1);
        view.setResultRef(ref);
        view.setPublishedManifestKey(manifestKey);
        view.setPublishedManifestSha256(manifestSha);
        return view;
    }
}
