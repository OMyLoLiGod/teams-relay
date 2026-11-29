import { Alert, Badge, Card, Col, Descriptions, Row, Statistic, Table, Tag, Typography } from 'antd'
import { CertInfo, get, Mode } from '../api'
import { t } from '../i18n'
import { cn, DaysLeftTag, fmtAgo, fmtDuration, fmtTime, Mono, useLoad } from '../util'

/* eslint-disable @typescript-eslint/no-explicit-any */
type Any = any

export default function Overview({ mode }: { mode: Mode }) {
  const { data, error } = useLoad<Any>(() => get('overview'), [], 10_000)
  if (error) return <Alert type="error" title={t('Failed to load', '加载失败')} description={error} showIcon />
  if (!data) return <Card loading />
  return mode === 'server' ? <ServerOverview d={data} /> : <AgentOverview d={data} />
}

function certSource(s: string) {
  return ({
    'presented by agent': t('presented by agent', 'agent 连接时出示'),
    'presented by server': t('presented by server', 'server 连接时出示'),
  } as Record<string, string>)[s] ?? s
}

function CertTable({ certs }: { certs: CertInfo[] }) {
  return (
    <Table<CertInfo>
      size="small"
      rowKey="fingerprint"
      pagination={false}
      dataSource={certs}
      columns={[
        { title: t('Role', '用途'), dataIndex: 'role', width: 80, render: (r: string) => <Tag>{r}</Tag> },
        { title: t('Certificate', '证书'), dataIndex: 'subject', render: (s: string) => <span title={s} style={{ whiteSpace: 'nowrap' }}>{cn(s)}</span> },
        { title: t('Source', '来源'), dataIndex: 'source', render: certSource },
        { title: t('Expires', '到期'), dataIndex: 'notAfter', width: 110, render: (x: string) => new Date(x).toLocaleDateString() },
        { title: t('Remaining', '剩余'), dataIndex: 'daysLeft', width: 140, render: (d: number) => <DaysLeftTag days={d} /> },
      ]}
    />
  )
}

function ExpiringAlert({ certs }: { certs: CertInfo[] }) {
  const expiring = certs.filter((c) => c.daysLeft < 30)
  if (expiring.length === 0) return null
  return (
    <Col span={24}>
      <Alert type="warning" showIcon
        title={t(`${expiring.length} certificate(s) expire within 30 days`, `${expiring.length} 张证书 30 天内到期`)}
        description={t('See docs/mtls.md for how to renew.', '续期步骤见 docs/mtls.md。')} />
    </Col>
  )
}

function ServerOverview({ d }: { d: Any }) {
  const a = d.agent
  const counts: Record<string, number> = d.messages.counts ?? {}
  const pending = (counts.QUEUED ?? 0) + (counts.INFLIGHT ?? 0)
  const failed = (counts.FAILED ?? 0) + (counts.EXPIRED ?? 0)
  return (
    <Row gutter={[16, 16]}>
      {!a.connected && (
        <Col span={24}>
          <Alert
            type="error"
            showIcon
            title={t('The Mac agent is offline: all proxy calls return 503 and Teams messages wait in the queue',
              'Mac agent 不在线：转发全部返回 503，Teams 消息在队列里等待')}
            description={a.lastDisconnectAt ? `${t('Disconnected at', '断开于')} ${fmtTime(a.lastDisconnectAt)} (${a.lastDisconnectReason ?? ''})` : undefined}
          />
        </Col>
      )}
      {d.outbox && d.outbox.stuckFiles > 0 && (
        <Col span={24}>
          <Alert type="warning" showIcon
            title={t(`${d.outbox.stuckFiles} file(s) in OneDrive have not been picked up by Power Automate (oldest: ${Math.round(d.outbox.oldestStuckSeconds / 60)} min)`,
              `OneDrive 里有 ${d.outbox.stuckFiles} 个文件没有被 Power Automate 处理（最早的 ${Math.round(d.outbox.oldestStuckSeconds / 60)} 分钟）`)}
            description={t('Check OneDrive sync and the Flow on the Mac.', '检查 Mac 上的 OneDrive 同步和 Flow 是否正常。')} />
        </Col>
      )}
      <ExpiringAlert certs={d.certificates} />
      <Col xs={24} md={12}>
        <Card style={{ height: "100%" }} title={t('Mac agent connection', 'Mac agent 连接')}>
          <Descriptions column={1} size="small" items={[
            { label: t('Status', '状态'), children: a.connected ? <Badge status="success" text={t('Online', '在线')} /> : <Badge status="error" text={t('Offline', '离线')} /> },
            ...(a.connected ? [
              { label: t('Certificate CN', '证书 CN'), children: a.commonName },
              { label: t('Remote address', '来源地址'), children: <Mono>{a.remoteAddress}</Mono> },
              { label: t('Agent version', 'agent 版本'), children: a.version },
              { label: t('Connected for', '已连接'), children: `${fmtDuration(a.connectedAt)} (${t('since', '起始')} ${fmtTime(a.connectedAt)})` },
              { label: t('Active proxy calls', '进行中的转发'), children: a.activeProxyStreams },
            ] : []),
            { label: t('Last disconnect', '上次断开'), children: a.lastDisconnectAt ? `${fmtTime(a.lastDisconnectAt)} ${a.lastDisconnectReason ?? ''}` : '-' },
          ]} />
        </Card>
      </Col>
      <Col xs={24} md={12}>
        <Card style={{ height: "100%" }} title={t('Teams message queue (in memory)', 'Teams 消息队列（内存）')}>
          <Row gutter={16}>
            <Col span={8}><Statistic title={t('Pending', '待发送')} value={pending} styles={{ content: { color: pending > 0 && !a.connected ? '#cf1322' : undefined } }} /></Col>
            <Col span={8}><Statistic title={t('Delivered', '已送达')} value={counts.DELIVERED ?? 0} /></Col>
            <Col span={8}><Statistic title={t('Failed / expired', '失败 / 过期')} value={failed} styles={{ content: { color: failed > 0 ? '#d46b08' : undefined } }} /></Col>
          </Row>
          <Typography.Paragraph type="secondary" style={{ marginTop: 12, marginBottom: 0 }}>
            {t(`Queue limit ${d.messages.maxQueued}; undelivered messages expire after ${d.messages.ttl}; finished messages are kept for ${d.messages.retention}. The queue is lost when the server restarts.`,
              `队列上限 ${d.messages.maxQueued}；未送达超过 ${d.messages.ttl} 标记过期；完结的消息保留 ${d.messages.retention}。server 重启后队列清空。`)}
          </Typography.Paragraph>
          {d.outbox && (
            <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
              {t(`OneDrive backlog: ${d.outbox.stuckFiles} file(s) (reported ${fmtAgo(d.outbox.reportedAt)})`,
                `OneDrive 积压：${d.outbox.stuckFiles} 个（${fmtAgo(d.outbox.reportedAt)}上报）`)}
            </Typography.Paragraph>
          )}
        </Card>
      </Col>
      <Col xs={24} md={12}>
        <Card style={{ height: "100%" }} title="relay server">
          <Descriptions column={1} size="small" items={[
            { label: t('Version', '版本'), children: d.server.version },
            { label: t('Uptime', '已运行'), children: `${fmtDuration(d.server.startedAt)} (${t('started', '启动于')} ${fmtTime(d.server.startedAt)})` },
            { label: t('Local API', '本机 API'), children: <Mono>{d.server.httpListen}</Mono> },
            { label: t('Agent port (mTLS)', 'agent 端口（mTLS）'), children: <Mono>{d.server.agentListen}</Mono> },
            { label: t('Accepted agent CN', '接受的 agent CN'), children: d.server.allowedAgentCn },
            { label: 'Java', children: d.server.java },
            { label: t('Callers', '调用方'), children: <div>{d.callers}<div style={{ color: '#888' }}><Mono>{d.callersSource}</Mono></div></div> },
            { label: t('Mac whitelist', 'Mac 白名单'), children: d.routesReported == null ? t('not reported by the agent', 'agent 未上报') : t(`${d.routesReported} route(s)`, `${d.routesReported} 条路由`) },
          ]} />
        </Card>
      </Col>
      <Col xs={24} md={12}>
        <Card style={{ height: "100%" }} title={t('Certificates', '证书')}>
          <CertTable certs={d.certificates} />
        </Card>
      </Col>
    </Row>
  )
}

function AgentOverview({ d }: { d: Any }) {
  const l = d.link
  return (
    <Row gutter={[16, 16]}>
      {!l.connected && (
        <Col span={24}>
          <Alert type="error" showIcon title={t('Not connected to the Linux server (retrying automatically)', '没有连上 Linux server（会自动重连）')}
            description={l.lastError ? `${fmtTime(l.lastErrorAt)}: ${l.lastError}` : l.lastDisconnectReason} />
        </Col>
      )}
      {d.sink.stuckFiles > 0 && (
        <Col span={24}>
          <Alert type="warning" showIcon
            title={t(`${d.sink.stuckFiles} file(s) in the OneDrive outbox have not been processed`, `OneDrive 发件箱里有 ${d.sink.stuckFiles} 个文件没有被处理`)}
            description={t('Check that OneDrive is syncing and the Power Automate flow is turned on.', '检查 OneDrive 是否在同步、Power Automate 的 Flow 是否开启。')} />
        </Col>
      )}
      <ExpiringAlert certs={d.certificates} />
      <Col xs={24} md={12}>
        <Card style={{ height: "100%" }} title={t('Connection to the Linux server', '到 Linux server 的连接')}>
          <Descriptions column={1} size="small" items={[
            { label: t('Status', '状态'), children: l.connected ? <Badge status="success" text={t('Connected', '已连接')} /> : <Badge status="error" text={t('Not connected', '未连接')} /> },
            { label: t('Server URL', 'server 地址'), children: <Mono>{l.serverUrl}</Mono> },
            { label: t('Connected for', '已连接'), children: l.connected ? `${fmtDuration(l.connectedAt)} (${t('since', '起始')} ${fmtTime(l.connectedAt)})` : '-' },
            { label: t('Last disconnect', '上次断开'), children: l.lastDisconnectAt ? `${fmtTime(l.lastDisconnectAt)} ${l.lastDisconnectReason ?? ''}` : '-' },
          ]} />
        </Card>
      </Col>
      <Col xs={24} md={12}>
        <Card style={{ height: "100%" }} title={t('Teams message output', 'Teams 消息出口')}>
          <Descriptions column={1} size="small" items={[
            { label: t('Type', '类型'), children: <Tag>{d.sink.type}</Tag> },
            ...(d.sink.outboxDir ? [{ label: t('OneDrive outbox', 'OneDrive 发件箱'), children: <Mono>{d.sink.outboxDir}</Mono> }] : []),
            ...(d.sink.tmpDir ? [{ label: t('Temp directory', '临时目录'), children: <Mono>{d.sink.tmpDir}</Mono> }] : []),
            ...(d.sink.webhookTargets ? [{ label: t('Webhook targets', 'webhook target'), children: (d.sink.webhookTargets as string[]).map((x) => <Tag key={x}>{x}</Tag>) }] : []),
            ...(d.sink.stuckFiles !== undefined ? [{ label: t('Backlog', '积压文件'), children: d.sink.stuckFiles }] : []),
            { label: t('Certificate expiry alerts go to', '证书到期提醒发到'), children: d.certExpiry.alertTarget || t('(log only)', '（只写日志）') },
          ]} />
          <Typography.Paragraph type="secondary" style={{ marginTop: 8, marginBottom: 0 }}>
            {t('The message output and certificate alerts are configured in agent.yml; restart the agent after changing them.',
              '消息出口和证书提醒在 agent.yml 里修改，改完重启 agent。')}
          </Typography.Paragraph>
        </Card>
      </Col>
      <Col xs={24} md={12}>
        <Card style={{ height: "100%" }} title="relay agent">
          <Descriptions column={1} size="small" items={[
            { label: t('Version', '版本'), children: d.agent.version },
            { label: t('Uptime', '已运行'), children: `${fmtDuration(d.agent.startedAt)} (${t('started', '启动于')} ${fmtTime(d.agent.startedAt)})` },
            { label: 'Java', children: <Mono>{`${d.agent.java}  ${d.agent.javaHome}`}</Mono> },
            { label: t('Trusted certificates for platforms', '访问平台时信任的证书'), children: <Mono>{d.agent.upstreamTrust}</Mono> },
            { label: t('Whitelist', '白名单'), children: <div>{t(`${d.routes} route(s)`, `${d.routes} 条路由`)}<div style={{ color: '#888' }}><Mono>{d.routesSource}</Mono></div></div> },
          ]} />
        </Card>
      </Col>
      <Col xs={24} md={12}>
        <Card style={{ height: "100%" }} title={t('Certificates', '证书')}>
          <CertTable certs={d.certificates} />
        </Card>
      </Col>
    </Row>
  )
}
