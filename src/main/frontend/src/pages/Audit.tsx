import { useState } from 'react'
import { Alert, Button, Card, Input, Select, Space, Switch, Table, Typography } from 'antd'
import { ReloadOutlined } from '@ant-design/icons'
import { AuditEvent, get, Mode } from '../api'
import { t } from '../i18n'
import { fmtBytes, fmtTime, Mono, OutcomeTag, useLoad } from '../util'

export default function Audit({ mode }: { mode: Mode }) {
  const [outcome, setOutcome] = useState<string | undefined>()
  const [caller, setCaller] = useState('')
  const [route, setRoute] = useState('')
  const [auto, setAuto] = useState(true)
  const params = new URLSearchParams({ limit: '1000' })
  if (outcome) params.set('outcome', outcome)
  if (caller.trim()) params.set('caller', caller.trim())
  if (route.trim()) params.set('route', route.trim())
  const { data, error, loading, reload } = useLoad<AuditEvent[]>(() => get(`audit?${params}`), [outcome, caller, route],
    auto ? 5_000 : undefined)

  const outcomes = mode === 'server'
    ? ['OK', 'DENY', 'FAIL', 'ABORT', 'UNAUTHORIZED']
    : ['OK', 'DENY', 'FAIL', 'ABORT', 'CANCELLED']

  return (
    <Card
      title={t('Proxy audit', '转发审计')}
      extra={
        <Space wrap>
          <Select allowClear placeholder={t('Outcome', '结果')} style={{ width: 150 }} value={outcome} onChange={setOutcome}
            options={outcomes.map((o) => ({ value: o, label: o }))} />
          <Input.Search allowClear placeholder={t('Caller', '调用方')} style={{ width: 160 }} onSearch={setCaller} />
          <Input.Search allowClear placeholder={t('Route', '路由')} style={{ width: 140 }} onSearch={setRoute} />
          <Space size={4}><Switch size="small" checked={auto} onChange={setAuto} /> {t('Auto refresh', '自动刷新')}</Space>
          <Button icon={<ReloadOutlined />} onClick={reload} loading={loading} />
        </Space>
      }
    >
      {error && <Alert type="error" title={error} showIcon style={{ marginBottom: 12 }} />}
      <Typography.Paragraph type="secondary">
        {mode === 'server'
          ? t('Recent proxy requests as seen by the server (the last 2000 are kept in memory and cleared on restart). Only the path is recorded, never the query string. The full record is in the relay.audit log.',
            '最近的转发请求（server 视角，内存里保留最近 2000 条，重启清空）。只记录路径，不记录查询串。完整记录在日志 relay.audit。')
          : t('Recent proxy requests as seen by the Mac: the whitelist decision and the result from the platform. Only the path is recorded, never the query string.',
            '最近的转发请求（Mac 视角：白名单判断和访问平台的结果）。只记录路径，不记录查询串。')}
      </Typography.Paragraph>
      <Table<AuditEvent>
        size="small"
        rowKey="seq"
        loading={loading && !data}
        dataSource={data ?? []}
        pagination={{ pageSize: 50, showSizeChanger: false }}
        columns={[
          { title: t('Time', '时间'), dataIndex: 'at', width: 170, render: fmtTime },
          { title: t('Outcome', '结果'), dataIndex: 'outcome', width: 130, render: (o: string) => <OutcomeTag outcome={o} /> },
          { title: t('Caller', '调用方'), dataIndex: 'caller', width: 150 },
          { title: t('Route', '路由'), dataIndex: 'route', width: 110 },
          { title: t('Method', '方法'), dataIndex: 'method', width: 75 },
          { title: t('Path', '路径'), dataIndex: 'path', render: (p: string) => <Mono>{p}</Mono> },
          { title: t('Status', '状态码'), dataIndex: 'status', width: 75 },
          { title: t('Size', '大小'), dataIndex: 'bytes', width: 90, render: fmtBytes },
          { title: t('Time taken', '耗时'), dataIndex: 'ms', width: 90, render: (ms: number | null) => (ms == null ? '-' : `${ms} ms`) },
          {
            title: t('Reason', '原因'), key: 'reason', ellipsis: true,
            render: (_, e) => (e.error || e.reason) && <span title={e.reason ?? ''}>{[e.error, e.reason].filter(Boolean).join(': ')}</span>,
          },
        ]}
      />
    </Card>
  )
}
