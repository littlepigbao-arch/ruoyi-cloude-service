package com.ruoyi.ai.controller;

import com.ruoyi.ai.domain.AiWorkbook;
import com.ruoyi.ai.service.AiWorkbookService;
import com.ruoyi.common.core.domain.R;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * AI 报表文档接口
 *
 * @author ruoyi
 */
@RestController
@RequestMapping("/ai/workbook")
public class AiWorkbookController
{
    @Autowired
    private AiWorkbookService workbookService;

    /** 创建侧硬化：旧分支血缘不匹配不得落 500；统一 409 业务错误。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public R<?> lineageConflict(IllegalArgumentException exception)
    {
        return R.fail(409, exception.getMessage());
    }

    /**
     * 查询当前用户的文档列表（不含内容）
     */
    @GetMapping("/list")
    public R<List<AiWorkbook>> list()
    {
        return workbookService.list();
    }

    /**
     * 创建文档；已有文档内容使用 working-state，名称使用 rename
     */
    @PostMapping("/save")
    public R<AiWorkbook> save(@RequestBody AiWorkbook workbook)
    {
        return workbookService.save(workbook);
    }

    /**
     * 查询单条文档（含完整快照内容）
     */
    @GetMapping("/{workbookId}")
    public R<AiWorkbook> get(@PathVariable Long workbookId)
    {
        return workbookService.get(workbookId);
    }

    /**
     * 删除文档
     */
    @DeleteMapping("/{workbookId}")
    public R<Void> remove(@PathVariable Long workbookId)
    {
        return workbookService.remove(workbookId);
    }

    /**
     * 重命名文档
     */
    @PutMapping("/rename")
    public R<AiWorkbook> rename(@RequestBody AiWorkbook workbook)
    {
        return workbookService.rename(workbook);
    }
}
