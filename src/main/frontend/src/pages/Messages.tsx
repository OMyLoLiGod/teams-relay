import { useState } from 'react'
import { Alert, Button, Card, Input, Select, Space, Switch, Table, Tag, Typography } from 'antd'
import { ReloadOutlined } from '@ant-design/icons'
import { get } from '../api'
import { t } from '../i18n'
import { fmtTime, Mono, MsgStatusTag, useLoad } from '../util'

interface Msg {
  id: string
  caller: string
  target: string
  title: string | null
  text: string | null
  level: string | null
  status: string
  attempts: number
  createdAt: string
  deliveredAt: string | null
  lastError: string | null
  idempotencyKey: string | null
}

const LEVEL_COLOR: Record<string, string> = { info: 'blue', warning: 'orange', error: 'red', success: 'green' }

export default function Messages() {
  const [status, setStatus] = useState<string | undefined>()
  const [q, setQ] = useState('')
  const [auto, setAuto] = useState(true)
  const params = new URLSearchParams()
  if (status) params.set('status', status)
  if (q.trim()) params.set('q', q.trim())
  const { data, error, loading, reload } = useLoad<Msg[]>(() => get(`messages?${params}`), [status, q], auto ? 10_000 : undefined)

  return (
    <Card
      title={t('Teams messages', 'Teams 消息')}
      extra={
        <Space wrap>
          <Select allowClear placeholder={t('Status', '状态')} style={{ width: 130 }} value={status} onChange={setStatus}
            options={['QUEUED', 'INFLIGHT', 'DELIVERED', 'FAILED', 'EXPIRED'].map((s) => ({ value: s, label: s }))} />
          <Input.Search allowClear placeholder={t('Search title, text, target, id', '搜索标题、内容、target、id')} style={{ width: 260 }} onSearch={setQ} />
          <Space size={4}><Switch size="small" checked={auto} onChange={setAuto} /> {t('Auto refresh', '自动刷新')}</Space>
          <Button icon={<ReloadOutlined />} onClick={reload} loading={loading} />
        </Space>
      }
    >
      {error && <Alert type="error" title={error} showIcon style={{ marginBottom: 12 }} />}
      <Typography.Paragraph type="secondary">
        {t('Kept in server memory only: finished messages are removed after a while, and everything is lost when the server restarts.',
          '只保存在 server 内存里：已完结的消息保留一段时间后自动删除，server 重启后清空。')}
      </Typography.Paragraph>
      <Table<Msg>
        size="small"
        rowKey="id"
        loading={loading && !data}
        dataSource={data ?? []}
        pagination={{ pageSize: 50, showSizeChanger: false }}
        expandable={{
          expandedRowRender: (m) => (
            <Space orientation="vertical" style={{ width: '100%' }}>
              <div><b>id: </b><Mono>{m.id}</Mono></div>
              {m.idempotencyKey && <div><b>{t('Idempotency key', '幂等键')}: </b><Mono>{m.idempotencyKey}</Mono></div>}
              {m.lastError && <Alert type="error" title={m.lastError} />}
              <pre style={{ whiteSpace: 'pre-wrap', margin: 0, background: '#fafafa', padding: 8 }}>{m.text}</pre>
            </Space>
          ),
        }}
        columns={[
          { title: t('Time', '时间'), dataIndex: 'createdAt', width: 170, render: fmtTime },
          { title: t('Caller', '调用方'), dataIndex: 'caller', width: 150 },
          { title: t('Teams group', 'Teams 群'), dataIndex: 'target', width: 110, render: (x) => <Tag>{x}</Tag> },
          { title: t('Level', '级别'), dataIndex: 'level', width: 80, render: (l: string | null) => l && <Tag color={LEVEL_COLOR[l]}>{l}</Tag> },
          { title: t('Title', '标题'), dataIndex: 'title', ellipsis: true },
          { title: t('Status', '状态'), dataIndex: 'status', width: 110, render: (s: string) => <MsgStatusTag status={s} /> },
          { title: t('Tries', '尝试'), dataIndex: 'attempts', width: 60 },
          { title: t('Delivered', '送达'), dataIndex: 'deliveredAt', width: 170, render: fmtTime },
        ]}
      />
    </Card>
  )
}
