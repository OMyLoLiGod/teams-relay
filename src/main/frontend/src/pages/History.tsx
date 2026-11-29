import { useState } from 'react'
import { Alert, App, Button, Card, Modal, Popconfirm, Space, Table, Tabs, Tag, Typography } from 'antd'
import { Change, get, Mode, post, Version } from '../api'
import { getLang, t } from '../i18n'
import { DiffView, errText, fmtTime, Mono, useLoad } from '../util'

function actionInfo(action: string): { text: string; color: string } {
  const map: Record<string, { text: string; color: string }> = {
    import: { text: t('Import', '导入'), color: 'default' },
    create: { text: t('Create', '新建'), color: 'green' },
    update: { text: t('Update', '修改'), color: 'blue' },
    delete: { text: t('Delete', '删除'), color: 'red' },
    rotate: { text: t('Rotate token', '轮换令牌'), color: 'purple' },
    restore: { text: t('Restore', '回滚'), color: 'orange' },
  }
  return map[action] ?? { text: action, color: 'default' }
}

function ActionTag({ action }: { action: string }) {
  const a = actionInfo(action)
  return <Tag color={a.color}>{a.text}</Tag>
}

function summary(x: { summary: string; summaryZh?: string | null }) {
  return getLang() === 'zh' && x.summaryZh ? x.summaryZh : x.summary
}

export default function History({ mode, canWrite }: { mode: Mode; canWrite: boolean }) {
  const { message } = App.useApp()
  const changes = useLoad<Change[]>(() => get('config/changes'), [])
  const versions = useLoad<Version[]>(() => get('config/versions'), [])
  const [viewing, setViewing] = useState<{ id: string; content: string; current: string } | null>(null)
  const what = mode === 'server' ? t('callers (callers.yml)', '调用方（callers.yml）') : t('whitelist (routes.yml)', '白名单（routes.yml）')

  const view = async (id: string) => {
    try {
      const [v, cur] = await Promise.all([
        get<{ content: string }>(`config/versions/${id}`),
        get<{ content: string }>('config/current'),
      ])
      setViewing({ id, content: v.content, current: cur.content })
    } catch (e) {
      message.error(errText(e))
    }
  }

  const restore = async (id: string) => {
    try {
      await post(`config/versions/${id}/restore`)
      message.success(t(`Restored ${id}; effective immediately`, `已回滚到 ${id}，立即生效`))
      setViewing(null)
      changes.reload()
      versions.reload()
    } catch (e) {
      message.error(errText(e))
    }
  }

  return (
    <Card title={`${t('Change history', '变更记录')}: ${what}`}>
      <Typography.Paragraph type="secondary">
        {t('Every save in the UI keeps a full copy (the last 20 are kept). You can compare a version with the current configuration and restore it; a restore is recorded as a change too.',
          '每次在页面上保存都会留一个完整版本（保留最近 20 个），可以查看与当前的差异并回滚。回滚本身也会记录为一次变更。')}
      </Typography.Paragraph>
      <Tabs items={[
        {
          key: 'changes', label: t('Changes', '变更记录'), children: (
            <>
              {changes.error && <Alert type="error" title={changes.error} />}
              <Table<Change>
                size="small" rowKey={(c) => c.version + c.at} dataSource={changes.data ?? []} loading={changes.loading && !changes.data}
                pagination={{ pageSize: 50, showSizeChanger: false }}
                columns={[
                  { title: t('Time', '时间'), dataIndex: 'at', width: 170, render: fmtTime },
                  { title: t('By', '操作人'), dataIndex: 'user', width: 140 },
                  { title: t('Action', '动作'), dataIndex: 'action', width: 120, render: (a: string) => <ActionTag action={a} /> },
                  { title: t('What changed', '内容'), key: 'summary', render: (_, c) => summary(c) },
                  { title: t('Version', '版本'), dataIndex: 'version', width: 200, render: (v: string) => <Mono>{v}</Mono> },
                ]}
              />
            </>
          ),
        },
        {
          key: 'versions', label: t('Versions', '历史版本'), children: (
            <>
              {versions.error && <Alert type="error" title={versions.error} />}
              <Table<Version>
                size="small" rowKey="id" dataSource={versions.data ?? []} loading={versions.loading && !versions.data} pagination={false}
                columns={[
                  { title: t('Version', '版本'), dataIndex: 'id', width: 220, render: (v: string, _r, i) => <><Mono>{v}</Mono>{i === 0 && <Tag color="green" style={{ marginLeft: 6 }}>{t('current', '当前')}</Tag>}</> },
                  { title: t('Saved', '保存时间'), dataIndex: 'savedAt', width: 170, render: fmtTime },
                  { title: t('By', '操作人'), dataIndex: 'user', width: 140 },
                  { title: t('Action', '动作'), dataIndex: 'action', width: 120, render: (a: string) => <ActionTag action={a} /> },
                  { title: t('What changed', '内容'), key: 'summary', ellipsis: true, render: (_, v) => summary(v) },
                  { title: '', key: 'ops', width: 90, render: (_, v) => <Button size="small" onClick={() => view(v.id)}>{t('View', '查看')}</Button> },
                ]}
              />
            </>
          ),
        },
      ]} />
      <Modal
        open={viewing !== null}
        width={860}
        title={`${t('Version', '版本')} ${viewing?.id}`}
        onCancel={() => setViewing(null)}
        footer={
          <Space>
            <Button onClick={() => setViewing(null)}>{t('Close', '关闭')}</Button>
            {canWrite && (
              <Popconfirm title={t('Restore this version?', '回滚到这个版本？')} description={t('It takes effect immediately.', '保存后立即生效。')}
                onConfirm={() => viewing && restore(viewing.id)}>
                <Button type="primary" danger disabled={viewing?.content === viewing?.current}>{t('Restore this version', '回滚到这个版本')}</Button>
              </Popconfirm>
            )}
          </Space>
        }
      >
        <Typography.Paragraph>{t('Going from the current configuration to this version changes:', '从当前配置变成这个版本会有以下变化：')}</Typography.Paragraph>
        {viewing && <DiffView before={viewing.current} after={viewing.content} />}
      </Modal>
    </Card>
  )
}
