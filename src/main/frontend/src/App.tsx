import { useCallback, useContext, useEffect, useMemo, useState } from 'react'
import { Alert, Button, Card, Input, Layout, Menu, Space, Spin, Tag, Typography } from 'antd'
import {
  AuditOutlined,
  DashboardOutlined,
  ExperimentOutlined,
  HistoryOutlined,
  LogoutOutlined,
  MessageOutlined,
  SafetyOutlined,
  TeamOutlined,
} from '@ant-design/icons'
import { ApiError, get, getToken, Me, setToken, setUnauthorizedHandler } from './api'
import { errText } from './util'
import { LangContext, LangSwitch, t } from './i18n'
import Overview from './pages/Overview'
import Messages from './pages/Messages'
import Audit from './pages/Audit'
import RoutesView from './pages/RoutesView'
import Callers from './pages/Callers'
import RoutesEditor from './pages/RoutesEditor'
import RuleTester from './pages/RuleTester'
import History from './pages/History'

type PageKey = 'overview' | 'messages' | 'audit' | 'routes' | 'callers' | 'tester' | 'history'

const PAGE_KEY = 'relay-admin-page'

export default function App() {
  const { lang } = useContext(LangContext)
  const [me, setMe] = useState<Me | null>(null)
  const [checking, setChecking] = useState(true)
  const [loginError, setLoginError] = useState<string | null>(null)
  const [page, setPage] = useState<PageKey>(() => {
    try {
      return (sessionStorage.getItem(PAGE_KEY) as PageKey) || 'overview'
    } catch {
      return 'overview'
    }
  })

  const loadMe = useCallback(async () => {
    setChecking(true)
    try {
      setMe(await get<Me>('me'))
      setLoginError(null)
    } catch (e) {
      setMe(null)
      if (e instanceof ApiError && e.status === 401) {
        setLoginError(getToken() ? t('The token is wrong or no longer valid', '令牌不正确或已失效') : null)
        setToken(null)
      } else {
        setLoginError(errText(e))
      }
    } finally {
      setChecking(false)
    }
  }, [])

  useEffect(() => {
    setUnauthorizedHandler(() => {
      setToken(null)
      setMe(null)
      setLoginError(t('Your session has expired, please enter the token again', '登录已失效，请重新输入令牌'))
    })
    loadMe()
  }, [loadMe])

  useEffect(() => {
    try {
      sessionStorage.setItem(PAGE_KEY, page)
    } catch {
      // ignore
    }
  }, [page])

  const menu = useMemo(() => {
    if (!me) return []
    const common = [{ key: 'overview', icon: <DashboardOutlined />, label: t('Overview', '总览') }]
    if (me.mode === 'server') {
      return [
        ...common,
        { key: 'messages', icon: <MessageOutlined />, label: t('Teams messages', 'Teams 消息') },
        { key: 'audit', icon: <AuditOutlined />, label: t('Proxy audit', '转发审计') },
        { key: 'routes', icon: <SafetyOutlined />, label: t('Mac whitelist (read-only)', 'Mac 白名单（只读）') },
        { key: 'callers', icon: <TeamOutlined />, label: t('Callers', '调用方') },
        { key: 'history', icon: <HistoryOutlined />, label: t('Change history', '变更记录') },
      ]
    }
    return [
      ...common,
      { key: 'routes', icon: <SafetyOutlined />, label: t('Whitelist', '白名单') },
      { key: 'tester', icon: <ExperimentOutlined />, label: t('Rule tester', '规则测试') },
      { key: 'audit', icon: <AuditOutlined />, label: t('Proxy audit', '转发审计') },
      { key: 'history', icon: <HistoryOutlined />, label: t('Change history', '变更记录') },
    ]
  }, [me, lang])

  if (checking && !me) {
    return (
      <div style={{ height: '100vh', display: 'grid', placeItems: 'center' }}>
        <Spin />
      </div>
    )
  }
  if (!me) {
    return <Login error={loginError} onLogin={(tok) => { setToken(tok); loadMe() }} />
  }

  const valid = menu.some((m) => m.key === page) ? page : 'overview'
  const canWrite = me.role === 'admin'

  return (
    <Layout style={{ minHeight: '100vh' }}>
      <Layout.Sider breakpoint="lg" collapsedWidth={0} theme="light" width={220}>
        <div style={{ padding: '16px 20px', fontWeight: 600, fontSize: 16 }}>
          {t('Relay admin', 'Relay 管理')}
          <div style={{ marginTop: 4 }}>
            {me.mode === 'server'
              ? <Tag color="blue">Linux server</Tag>
              : <Tag color="purple">{t('Mac agent local console', 'Mac agent 本机控制台')}</Tag>}
          </div>
        </div>
        <Menu mode="inline" selectedKeys={[valid]} items={menu} onClick={(e) => setPage(e.key as PageKey)} />
      </Layout.Sider>
      <Layout>
        <Layout.Header style={{ background: '#fff', padding: '0 20px', display: 'flex', justifyContent: 'flex-end', alignItems: 'center' }}>
          <Space>
            <LangSwitch />
            <Typography.Text type="secondary">relay {me.version}</Typography.Text>
            <Typography.Text>{me.name}</Typography.Text>
            <Tag color={canWrite ? 'green' : 'default'}>{canWrite ? t('Can edit', '可修改') : t('Read-only', '只读')}</Tag>
            <Button size="small" icon={<LogoutOutlined />} onClick={() => { setToken(null); setMe(null) }}>
              {t('Log out', '退出')}
            </Button>
          </Space>
        </Layout.Header>
        <Layout.Content style={{ padding: 20 }}>
          {valid === 'overview' && <Overview mode={me.mode} />}
          {valid === 'messages' && <Messages />}
          {valid === 'audit' && <Audit mode={me.mode} />}
          {valid === 'routes' && me.mode === 'server' && <RoutesView />}
          {valid === 'routes' && me.mode === 'agent' && <RoutesEditor />}
          {valid === 'callers' && <Callers canWrite={canWrite} />}
          {valid === 'tester' && <RuleTester />}
          {valid === 'history' && <History mode={me.mode} canWrite={canWrite} />}
        </Layout.Content>
      </Layout>
    </Layout>
  )
}

interface Info {
  mode: 'server' | 'agent'
  enabled: boolean
}

const SHA256 = /^[0-9a-fA-F]{64}$/

function Login({ error, onLogin }: { error: string | null; onLogin: (token: string) => void }) {
  const [token, setTok] = useState('')
  const [info, setInfo] = useState<Info | null>(null)
  useEffect(() => {
    get<Info>('info').then(setInfo).catch(() => setInfo(null))
  }, [])
  const looksLikeDigest = SHA256.test(token.trim())
  const submit = () => token.trim() && !looksLikeDigest && onLogin(token.trim())

  return (
    <div style={{ minHeight: '100vh', display: 'grid', placeItems: 'center', background: '#f5f5f5', padding: 16 }}>
      <Card
        title={info?.mode === 'agent' ? t('Relay — Mac local console', 'Relay — Mac 本机控制台')
          : info?.mode === 'server' ? t('Relay — server admin', 'Relay — server 管理页面') : t('Relay admin', 'Relay 管理')}
        extra={<LangSwitch />}
        style={{ width: 480, maxWidth: '100%' }}
      >
        <Space orientation="vertical" style={{ width: '100%' }}>
          {error && <Alert type="error" title={error} showIcon />}
          {info?.mode === 'server' && !info.enabled && (
            <Alert type="warning" showIcon title={t('The admin UI is not enabled on this server', '这台 server 没有启用管理页面')}
              description={t('Add relay.server.admin.users to server.yml and restart the server (see README section 9).',
                '在 server.yml 里配置 relay.server.admin.users 后重启 server（见 README 第 9 节）。')} />
          )}
          {info?.mode !== 'agent' && (
            <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
              {t('Enter your admin token: the token itself, as given to you by the relay admin (a long random string, e.g. from openssl rand -hex 24).',
                '输入管理员令牌：relay 管理员交给你的令牌原文（一长串随机字符，例如用 openssl rand -hex 24 生成的）。')}
              <br />
              {t('Not the user name, and not the token-sha256 value in server.yml — the server only stores that digest, it cannot be used to log in.',
                '不是用户名，也不是 server.yml 里的 token-sha256 —— 那是令牌的摘要，服务器只存摘要，不能用来登录。')}
            </Typography.Paragraph>
          )}
          {info?.mode !== 'server' && (
            <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
              {info?.mode === 'agent'
                ? t('This is the Mac local console. Run this on the Mac to open it with the token filled in:',
                  '这是 Mac 本机控制台。在这台 Mac 上运行下面的命令，会自动带上令牌打开：')
                : t('Mac local console: run this on the Mac to open it with the token filled in:',
                  'Mac 本机控制台：在 Mac 上运行下面的命令，会自动带上令牌打开：')}
              <br />
              <Typography.Text code>~/relay/bin/agent.sh console</Typography.Text>
              <br />
              {t('Or paste the content of ~/.relay/console-token. The server admin token does not work here.',
                '也可以粘贴 ~/.relay/console-token 文件的内容。server 的管理员令牌在这里无效。')}
            </Typography.Paragraph>
          )}
          <Input.Password
            placeholder={info?.mode === 'agent' ? t('Console token', '控制台令牌') : t('Admin token', '管理员令牌')}
            value={token}
            status={looksLikeDigest ? 'warning' : undefined}
            onChange={(e) => setTok(e.target.value)}
            onPressEnter={submit}
            autoFocus
          />
          {looksLikeDigest && (
            <Alert type="warning" showIcon
              title={t('This looks like a SHA-256 digest (64 hex characters), e.g. the token-sha256 value from server.yml. Enter the original token instead.',
                '这看起来是 SHA-256 摘要（64 位十六进制），比如 server.yml 里的 token-sha256。请输入令牌原文。')} />
          )}
          <Button type="primary" block disabled={!token.trim() || looksLikeDigest} onClick={submit}>
            {t('Log in', '登录')}
          </Button>
        </Space>
      </Card>
    </div>
  )
}
