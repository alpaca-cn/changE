package com.change.web;

import com.change.kb.KbDocumentService;
import com.change.kb.KbLibraryService;
import com.change.kb.KbSearchService;
import com.change.kb.KbUploadService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 知识库接口（P3 上传 + P4 检索）。路径与响应形状见 {@code docs/接口文档.md} 第 4 节。
 *
 * <h2>状态码不是随手写的</h2>
 *
 * <ul>
 *   <li>建库 {@code 201}：确实创建了新资源。</li>
 *   <li>上传完成 {@code 202 Accepted}：合并与异步解析已经受理，**还没处理完**。
 *       返回 200 会暗示「已经好了」，而用户马上搜是搜不到的；202 对应前端轮询列表。</li>
 *   <li>删除 {@code 204}：没有响应体。删除用标准 {@code DELETE}——反代是 Nginx
 *       （不是旧桌面端的白名单 http.rs），它不拦 DELETE，没必要为了旧约束改成 POST。</li>
 * </ul>
 *
 * <p>所有异常形状由 {@link ApiErrors} 统一成 {@code {error: "..."}}：
 * 400（参数错）/ 403（身份不够）/ 404（不存在或不可见）/ 503（对象存储、ES 不可用）。
 */
@RestController
@RequestMapping("/api/kb")
public class KbController {

    private final KbLibraryService libraries;
    private final KbUploadService uploads;
    private final KbDocumentService documents;
    private final KbSearchService search;

    public KbController(KbLibraryService libraries, KbUploadService uploads,
                        KbDocumentService documents, KbSearchService search) {
        this.libraries = libraries;
        this.uploads = uploads;
        this.documents = documents;
        this.search = search;
    }

    /** 当前用户可见的知识库（自己的私有库 + 公共库；管理员看全部）。 */
    @GetMapping("/libraries")
    public List<KbLibraryService.LibraryView> libraries() {
        return libraries.list();
    }

    /** 新建知识库。公共库只有管理员能建。 */
    @PostMapping("/libraries")
    @ResponseStatus(HttpStatus.CREATED)
    public KbLibraryService.LibraryView createLibrary(
            @RequestBody(required = false) KbLibraryService.CreateRequest req) {
        return libraries.create(req);
    }

    /** 分片上传第一步：初始化并拿到每个分片的预签名 PUT URL。 */
    @PostMapping("/upload/init")
    public KbUploadService.UploadInit initUpload(
            @RequestBody(required = false) KbUploadService.InitRequest req) {
        return uploads.init(req);
    }

    /** 分片上传第三步：服务端合并分片并触发异步解析。返回 202。 */
    @PostMapping("/upload/complete")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public KbUploadService.CompleteResult completeUpload(
            @RequestBody(required = false) CompleteRequest req) {
        return uploads.complete(req == null ? null : req.uploadId());
    }

    /** 文档列表（前端轮询它看处理状态）。 */
    @GetMapping("/libraries/{id}/documents")
    public KbDocumentService.DocumentPage listDocuments(
            @PathVariable("id") long libraryId,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        return documents.list(libraryId, page, size);
    }

    /** 删除文档：ES chunk、对象与分片、数据库记录一起删。 */
    @DeleteMapping("/documents/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteDocument(@PathVariable("id") long documentId) {
        documents.delete(documentId);
    }

    /** 检索（调试用）：BM25 + kNN + RRF，返回带各分路排名的命中片段。 */
    @GetMapping("/search")
    public KbSearchService.SearchView search(
            @RequestParam("q") String q,
            @RequestParam(value = "libraryId", required = false) Long libraryId,
            @RequestParam(value = "topK", required = false) Integer topK) {
        return search.search(q, libraryId, topK);
    }

    /** complete 的请求体。 */
    public record CompleteRequest(String uploadId) {}
}
