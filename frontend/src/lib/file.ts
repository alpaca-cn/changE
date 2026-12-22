/**
 * 对话附件（P8）：文件按钮选的文件 → 随 chat 帧发出去的数据。
 *
 * - 所有被接受的文件（png / jpg / jpeg / webp / pdf / docx / txt / md / csv）都读成
 *   base64 data URL，随 `attachments` 发送，由后端 `AttachmentExtractor` 统一处理：
 *   pdf→Tika、docx→POI、txt/md/csv→UTF-8、图片→视觉模型转成「文字转录 + 画面描述」。
 *   这样**纯文本的主模型（如 deepseek-chat）也能读图片**——P8 真机验证过。
 * - 旧的 `imageDataUrl` 直传通道在后端仍保留（把图片直接给支持视觉的主模型看），
 *   但前端选文件默认不再走它：DeepSeek 纯文本模型收到 image_url 会直接报模型侧错误。
 *
 * 为什么不在这里解析 pdf / docx：解析要用 Tika/POI，前端没有也不该有这份重量；
 * 后端的抽取口径同时服务于知识库与对话，两处共用一份代码才不会「同一个 PDF 在两处读出不同文字」。
 *
 * 校验在选文件的那一刻做（类型 / 大小 / 最多 3 个），提示是中文；
 * 后端还会再校验一遍——前端校验只为即时反馈。
 */

export const MAX_FILES = 3;
export const MAX_FILE_BYTES = 5 * 1024 * 1024;

/** 允许上传的扩展名（与后端 AttachmentExtractor.ALLOWED_EXTENSIONS 对齐）。 */
export const ALLOWED_EXTENSIONS = [
  'png', 'jpg', 'jpeg', 'webp', 'pdf', 'docx', 'txt', 'md', 'csv',
] as const;

/** 文件按钮的 accept：图片 + pdf + docx + 文本。 */
export const FILE_ACCEPT =
  '.png,.jpg,.jpeg,.webp,.pdf,.docx,.txt,.md,.csv,image/png,image/jpeg,image/webp,application/pdf,application/vnd.openxmlformats-officedocument.wordprocessingml.document,text/plain,text/markdown,text/csv';

export interface PickedAttachment {
  key: string
  name: string
  mime: string
  dataUrl: string
}

let nextKey = 1;

function extensionOf(name: string): string {
  const i = name.lastIndexOf('.');
  return i < 0 || i === name.length - 1 ? '' : name.slice(i + 1).toLowerCase();
}

function humanSize(bytes: number): string {
  if (bytes >= 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
  return `${Math.max(1, Math.round(bytes / 1024))} KB`;
}

/** data URL 的 mime；读不到就退回 application/octet-stream。 */
function mimeOf(file: File): string {
  return file.type !== '' ? file.type : 'application/octet-stream';
}

/**
 * 读一个文件为附件。
 *
 * @throws Error 中文原因（类型不支持、太大、读取失败）
 */
export async function fileToAttachment(file: File): Promise<PickedAttachment> {
  const name = (file.name || '未命名文件').trim() || '未命名文件';
  const ext = extensionOf(name);
  if (!(ALLOWED_EXTENSIONS as readonly string[]).includes(ext)) {
    throw new Error(
      `不支持「${ext === '' ? '无扩展名' : '.' + ext}」文件。可以选：${ALLOWED_EXTENSIONS.map((e) => '.' + e).join(' / ')}`,
    );
  }
  if (file.size === 0) {
    throw new Error(`「${name}」是空文件`);
  }
  if (file.size > MAX_FILE_BYTES) {
    throw new Error(`「${name}」太大了（${humanSize(file.size)}），单个文件最多 5 MB`);
  }
  const dataUrl = await readAsDataUrl(file, name);
  return {
    key: `att-${nextKey++}`,
    name,
    mime: mimeOf(file),
    dataUrl,
  };
}

export function readAsDataUrl(file: File, name = '文件'): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      if (typeof reader.result === 'string') resolve(reader.result);
      else reject(new Error(`读取「${name}」失败`));
    };
    reader.onerror = () => reject(new Error(`读取「${name}」失败`));
    reader.readAsDataURL(file);
  });
}

/** 测试与纯函数复用：扩展名是否被允许。 */
export function isAllowedFile(name: string): boolean {
  return (ALLOWED_EXTENSIONS as readonly string[]).includes(extensionOf(name));
}
