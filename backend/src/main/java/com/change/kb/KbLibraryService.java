package com.change.kb;

import com.change.domain.KbDocument;
import com.change.domain.KbLibrary;
import com.change.repo.KbDocumentRepo;
import com.change.repo.KbLibraryRepo;
import com.change.security.CurrentUser;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * 知识库（文件夹）的创建、列清单与权限判定。
 *
 * <h2>权限模型只有三条规则</h2>
 *
 * <ol>
 *   <li><b>公共库</b>（{@code visibility=PUBLIC}，{@code user_id NULL}）：所有人可读可检索，
 *       只有管理员能建、能往里传文档。</li>
 *   <li><b>私有库</b>：只有所有者（{@code user_id}）能读、能传、能搜。**管理员也不例外**——
 *       需求写的是「个人库：每人独立，仅本人可检索」，体检报告这类文件不该因为对方是
 *       管理员就能看。所以这里没有「管理员看全部」的分支（接口文档 4.2 那句
 *       「管理员额外看到全部」按需求收紧，见文档修订）。</li>
 *   <li>越权读/写一律抛 {@link KbNotFoundException}（当作不存在），只有「身份不够」的
 *       才抛 {@link KbForbiddenException}（403）。</li>
 * </ol>
 *
 * <h2>为什么读权限集中在服务层，而不是控制器各写各的</h2>
 *
 * 列库、列文档、上传、删除、检索五条路径都要判「这个库我能不能看」。分散写五份，
 * 漏掉其中一份的表现是**静默的**：不报错，只是把别人的数据返回了。所以五个入口
 * 都调这里的 {@link #requireReadable} / {@link #requireWritable}。
 */
@Service
public class KbLibraryService {

    private final KbLibraryRepo libraries;
    private final KbDocumentRepo documents;

    public KbLibraryService(KbLibraryRepo libraries, KbDocumentRepo documents) {
        this.libraries = libraries;
        this.documents = documents;
    }

    /** 列表里的一行。`docCount` 含上传中/处理中的文档，`docReady`/`docFailed` 分开数。 */
    public record LibraryView(long id, String name, String visibility, String description,
                              long docCount, long docReady, long docFailed,
                              LocalDateTime createdAt) {}

    /** 新建知识库的入参。`visibility` 省略 = PRIVATE。 */
    public record CreateRequest(String name, String visibility, String description) {}

    /**
     * 当前用户可见的库：自己的私有库 + 所有公共库。**管理员也是同一条规则**：
     * 管理员能建公共库，但看不到别人的私有库（见类注释的隐私决定）。
     *
     * <p>计数走三条 count 查询而不是把文档全捞出来再数：库里的文档数对个人用户是几十，
     * 但「几十 × 库数」在列表页每次刷新都全表拉一遍没有意义。
     */
    public List<LibraryView> list() {
        long userId = CurrentUser.requireId();
        List<KbLibrary> visible =
                libraries.findByUserIdOrVisibilityOrderByIdAsc(userId, KbLibrary.VISIBILITY_PUBLIC);

        List<LibraryView> out = new ArrayList<>(visible.size());
        for (KbLibrary lib : visible) {
            out.add(new LibraryView(
                    lib.id, lib.name, lib.visibility, lib.description,
                    documents.countByLibraryId(lib.id),
                    documents.countByLibraryIdAndStatus(lib.id, KbDocument.STATUS_READY),
                    documents.countByLibraryIdAndStatus(lib.id, KbDocument.STATUS_FAILED),
                    lib.createdAt));
        }
        return out;
    }

    /** 新建知识库。公共库只有管理员能建（其他用户 403）。 */
    public LibraryView create(CreateRequest req) {
        long userId = CurrentUser.requireId();
        if (req == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        String name = req.name() == null ? "" : req.name().trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("知识库名称不能为空");
        }
        if (name.length() > 100) {
            throw new IllegalArgumentException("知识库名称不能超过 100 字");
        }
        String visibility = req.visibility() == null || req.visibility().isBlank()
                ? KbLibrary.VISIBILITY_PRIVATE
                : req.visibility().trim().toUpperCase(Locale.ROOT);
        if (!KbLibrary.VISIBILITIES.contains(visibility)) {
            throw new IllegalArgumentException("visibility 只能是 PUBLIC 或 PRIVATE");
        }
        if (KbLibrary.VISIBILITY_PUBLIC.equals(visibility) && !CurrentUser.isAdmin()) {
            throw new KbForbiddenException("只有管理员可以创建公共知识库");
        }
        String description = req.description() == null ? null : req.description().trim();
        if (description != null && description.isEmpty()) {
            description = null;
        }
        if (description != null && description.length() > 500) {
            throw new IllegalArgumentException("知识库描述不能超过 500 字");
        }

        KbLibrary lib = new KbLibrary();
        // 公共库的 user_id 是 NULL（见 KbLibrary 注释）；私有库归当前用户。
        lib.userId = KbLibrary.VISIBILITY_PUBLIC.equals(visibility) ? null : userId;
        lib.name = name;
        lib.visibility = visibility;
        lib.description = description;
        lib.createdAt = LocalDateTime.now();
        lib = libraries.save(lib);

        return new LibraryView(lib.id, lib.name, lib.visibility, lib.description, 0, 0, 0, lib.createdAt);
    }

    /**
     * 读权限：公共库人人可读；私有库只有所有者可读（**管理员也不例外**）。
     * 拿不到就抛 {@link KbNotFoundException}——**不区分「不存在」与「不是你的」**。
     */
    public KbLibrary requireReadable(long libraryId) {
        KbLibrary lib = libraries.findById(libraryId)
                .orElseThrow(() -> new KbNotFoundException("知识库不存在"));
        long userId = CurrentUser.requireId();
        if (lib.isPublic() || Objects.equals(lib.userId, userId)) {
            return lib;
        }
        throw new KbNotFoundException("知识库不存在");
    }

    /** 这个库是不是公共库（删文档时判断「管理员能否删公共库里的文档」用）。 */
    public boolean isPublicLibrary(long libraryId) {
        return libraries.findById(libraryId).map(KbLibrary::isPublic).orElse(false);
    }

    /**
     * 写权限（上传文档）：公共库只许管理员；私有库只许所有者（管理员也不能改别人的私有库）。
     */
    public KbLibrary requireWritable(long libraryId) {
        KbLibrary lib = libraries.findById(libraryId)
                .orElseThrow(() -> new KbNotFoundException("知识库不存在"));
        long userId = CurrentUser.requireId();
        if (lib.isPublic()) {
            if (!CurrentUser.isAdmin()) {
                throw new KbForbiddenException("只有管理员可以向公共知识库上传文档");
            }
            return lib;
        }
        if (!Objects.equals(lib.userId, userId)) {
            // 对非所有者（包括管理员）都当作不存在：不泄漏别人私有库的 id
            throw new KbNotFoundException("知识库不存在");
        }
        return lib;
    }
}
