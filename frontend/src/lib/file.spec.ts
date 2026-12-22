import {describe, expect, it} from 'vitest'
import {
  ALLOWED_EXTENSIONS,
  FILE_ACCEPT,
  MAX_FILE_BYTES,
  MAX_FILES,
  fileToAttachment,
  isAllowedFile,
} from './file'

/** 造一个最小 File：jsdom 的 File 没有 text 数组也能 size；这里按字节长度造。 */
function fakeFile(name: string, size = 4, type = ''): File {
  return new File([new Uint8Array(size)], name, { type })
}

describe('对话附件（lib/file）', () => {
  it('白名单与后端一致：png / jpg / jpeg / webp / pdf / docx / txt / md / csv', () => {
    expect([...ALLOWED_EXTENSIONS].sort()).toEqual(
      ['csv', 'docx', 'jpeg', 'jpg', 'md', 'pdf', 'png', 'txt', 'webp'].sort(),
    )
    expect(MAX_FILES).toBe(3)
    expect(MAX_FILE_BYTES).toBe(5 * 1024 * 1024)
  })

  it('accept 覆盖图片、pdf、docx 与文本（用户点「文件」时文件选择器能选到它们）', () => {
    for (const token of ['.png', '.jpg', '.jpeg', '.webp', '.pdf', '.docx', '.txt', '.md', '.csv', 'application/pdf']) {
      expect(FILE_ACCEPT).toContain(token)
    }
  })

  it('扩展名大小写不敏感；不支持的与无扩展名的被拒', () => {
    expect(isAllowedFile('a.PNG')).toBe(true)
    expect(isAllowedFile('报告.Docx')).toBe(true)
    expect(isAllowedFile('plan.pdf')).toBe(true)
    expect(isAllowedFile('notes.md')).toBe(true)
    expect(isAllowedFile('setup.exe')).toBe(false)
    expect(isAllowedFile('README')).toBe(false)
    expect(isAllowedFile('archive.zip')).toBe(false)
  })

  it('不支持的类型：中文报错并列出可选项', async () => {
    await expect(fileToAttachment(fakeFile('setup.exe', 4, 'application/octet-stream'))).rejects.toThrow(
      /不支持「\.exe」文件。可以选：.*\.pdf.*\.docx/,
    )
  })

  it('空文件与超过 5 MB 的文件被拒，提示中文原因', async () => {
    await expect(fileToAttachment(fakeFile('empty.txt', 0, 'text/plain'))).rejects.toThrow('「empty.txt」是空文件')
    await expect(fileToAttachment(fakeFile('big.pdf', MAX_FILE_BYTES + 1, 'application/pdf'))).rejects.toThrow(
      /太大了.*单个文件最多 5 MB/,
    )
  })

  it('pdf / docx / txt / 图片都读成 data URL（不再只收图片）；图片不压缩直传', async () => {
    const pdf = await fileToAttachment(fakeFile('计划.pdf', 3, 'application/pdf'))
    expect(pdf.name).toBe('计划.pdf')
    expect(pdf.mime).toBe('application/pdf')
    expect(pdf.dataUrl.startsWith('data:application/pdf;base64,')).toBe(true)
    expect(pdf.key).toMatch(/^att-\d+$/)

    const png = await fileToAttachment(fakeFile('meal.png', 4, 'image/png'))
    expect(png.mime).toBe('image/png')
    expect(png.dataUrl.startsWith('data:image/png;base64,')).toBe(true)

    const txt = await fileToAttachment(fakeFile('notes.md', 2, ''))
    // 浏览器没给 type 时退回 octet-stream（后端按扩展名分发，不看 mime）
    expect(txt.mime).toBe('application/octet-stream')
    expect(txt.dataUrl.startsWith('data:application/octet-stream;base64,')).toBe(true)
  })

  it('每个附件拿到不同的 key（同一文件选两次也能分别移除）', async () => {
    const a = await fileToAttachment(fakeFile('a.txt', 2, 'text/plain'))
    const b = await fileToAttachment(fakeFile('a.txt', 2, 'text/plain'))
    expect(a.key).not.toBe(b.key)
  })
})
