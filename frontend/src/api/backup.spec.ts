import {describe, expect, it} from 'vitest'
import { installFetchMock } from './__testing__/fetch-mock'



import { humanSize, createBackup, backupInfo } from './backup'

/** 底层是 fetch，形状与旧的 invoke 替身兼容，断言不用改。 */
const invokeMock = installFetchMock()



describe('备份接口', () => {
  it('大小显示成人能读的单位', () => {
    expect(humanSize(512)).toBe('512 B')
    expect(humanSize(2048)).toBe('2 KB')
    expect(humanSize(3 * 1024 * 1024)).toBe('3.0 MB')
  })

  it('0 字节也要显示出来，不能变成空字符串', () => {
    // 0 字节的备份是最坏的失败形态：看起来成功了，实际什么都没导出来
    expect(humanSize(0)).toBe('0 B')
  })

  it('导出用 POST，信息用 GET', async () => {
    invokeMock.mockReset()
    invokeMock.mockImplementation(async () => ({
      status: 200,
      body: JSON.stringify({ path: 'C:/x.db', bytes: 1, at: '', inDocuments: true }),
    }))
    await createBackup()
    await backupInfo()
    const methods = invokeMock.mock.calls.map((c) => (c[1] as { method: string }).method)
    expect(methods).toEqual(['POST', 'GET'])
  })
})
