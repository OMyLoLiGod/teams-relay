import { Alert, Card, Space, Table, Tag, Typography } from 'antd'
import { get, RouteSummary } from '../api'
import { t } from '../i18n'
import { fmtAgo, fmtTime, Mono, PathList, useLoad } from '../util'

interface Row {
  route: RouteSummary
  callers: string[]
}

interface Resp {
  reported: boolean
  reportedAt: string | null
  source: string | null
  agentConnected: boolean
  routes: Row[]
}

/** 路径规则摘要（server 只读页面和 Mac 编辑页面共用）。 */
export function PathRules({ r }: { r: { allowPaths: string[]; denyPaths: string[]; methodPaths: Record<string, string[]> } }) {
  const none = r.allowPaths.length === 0 && r.denyPaths.length === 0 && Object.keys(r.methodPaths).length === 0
  return (
    <Space orientation="vertical" size={2}>
      {r.allowPaths.length > 0 && <div>{t('Allow', '允许')}: <PathList items={r.allowPaths} color="green" /></div>}
      {r.denyPaths.length > 0 && <div>{t('Deny', '禁止')}: <PathList items={r.denyPaths} color="red" /></div>}
      {Object.entries(r.methodPaths).map(([m, ps]) => (
        <div key={m}>{t(`${m} only on`, `${m} 只能用于`)}: <PathList items={ps} color="orange" /></div>
      ))}
      {none && <span style={{ color: '#999' }}>{t('All paths', '所有路径')}</span>}
    </Space>
  )
}

/** server 端：Mac 白名单的只读视图（由 agent 上报）。 */
export default function RoutesView() {
  const { data, error, loading } = useLoad<Resp>(() => get('routes'), [], 30_000)
  return (
    <Card title={t('Mac whitelist (read-only)', 'Mac 白名单（只读）')}>
      <Alert
        type="info"
        showIcon
        style={{ marginBottom: 12 }}
        title={t('The whitelist can only be changed in the Mac local console', '白名单只能在 Mac 本机控制台修改')}
        description={t('This is the whitelist currently reported by the Mac agent. It cannot be edited here, so that a compromised Linux server cannot open it up. To allow a new endpoint, ask the Mac admin to run ~/relay/bin/agent.sh console on the Mac.',
          '这是 Mac agent 上报的当前白名单。为了让 Linux server 被攻破时也无法放开白名单，这里不提供修改功能。需要开放新接口时，请 Mac 管理员在本机运行 ~/relay/bin/agent.sh console 修改。')}
      />
      {error && <Alert type="error" title={error} showIcon style={{ marginBottom: 12 }} />}
      {data && !data.reported && <Alert type="warning" showIcon title={t('The agent has not reported its whitelist yet (it is offline, or an older version that does not report it)', 'agent 还没有上报白名单（agent 不在线，或是不支持上报的旧版本）')} />}
      {data?.reported && (
        <Typography.Paragraph type="secondary">
          {t('Reported', '上报于')} {fmtTime(data.reportedAt)} ({fmtAgo(data.reportedAt)}), {t('source', '来源')} {data.source}
          {!data.agentConnected && <Tag color="red" style={{ marginLeft: 8 }}>{t('The agent is offline; showing the last report', 'agent 当前不在线，以下为最后一次上报')}</Tag>}
        </Typography.Paragraph>
      )}
      <Table<Row>
        size="small"
        loading={loading && !data}
        rowKey={(r) => r.route.name}
        dataSource={data?.routes ?? []}
        pagination={false}
        scroll={{ x: 1100 }}
        columns={[
          { title: t('Route', '路由'), width: 120, render: (_, r) => <b>{r.route.name}</b> },
          { title: t('Platform URL', '平台地址'), width: 260, render: (_, r) => <Mono>{r.route.baseUrl}</Mono> },
          { title: t('Methods', '方法'), width: 130, render: (_, r) => r.route.allowMethods.map((m) => <Tag key={m} color={m === 'GET' || m === 'HEAD' ? 'green' : 'orange'}>{m}</Tag>) },
          { title: t('Path rules', '路径规则'), render: (_, r) => <PathRules r={r.route} /> },
          { title: t('Credentials injected by agent', 'agent 注入凭证'), width: 150, render: (_, r) => r.route.injectHeaderNames.length ? r.route.injectHeaderNames.map((h) => <Tag key={h}>{h}</Tag>) : '-' },
          { title: t('Timeout / concurrency', '超时 / 并发'), width: 120, render: (_, r) => `${r.route.responseTimeout} / ${r.route.maxConcurrent}` },
          { title: t('Callers allowed', '可以使用的调用方'), width: 180, render: (_, r) => r.callers.length ? r.callers.map((c) => <Tag key={c} color="blue">{c}</Tag>) : <span style={{ color: '#999' }}>{t('none', '无')}</span> },
        ]}
      />
    </Card>
  )
}
