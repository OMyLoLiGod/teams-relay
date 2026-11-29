import { useState } from 'react'
import { Alert, App, Button, Card, Form, Input, Modal, Popconfirm, Select, Space, Switch, Table, Tag, Tooltip, Typography } from 'antd'
import { CopyOutlined, DeleteOutlined, EditOutlined, KeyOutlined, PlusOutlined, WarningOutlined } from '@ant-design/icons'
import { del, get, post, put } from '../api'
import { t } from '../i18n'
import { errText, Mono, useLoad } from '../util'

interface CallerRow {
  name: string
  description: string | null
  routes: string[]
  messages: boolean
  tokenFingerprint: string
  unknownRoutes: string[]
}

interface Resp {
  source: string
  managedByFile: boolean
  knownRoutes: string[] | null
  callers: CallerRow[]
}

interface Issued {
  name: string
  token: string
  tokenSha256: string
}

interface FormValues {
  name: string
  description?: string
  routes: string[]
  messages: boolean
}

export default function Callers({ canWrite }: { canWrite: boolean }) {
  const { message } = App.useApp()
  const { data, error, loading, reload } = useLoad<Resp>(() => get('callers'), [])
  const [editing, setEditing] = useState<CallerRow | 'new' | null>(null)
  const [issued, setIssued] = useState<Issued | null>(null)
  const [saving, setSaving] = useState(false)
  const [form] = Form.useForm<FormValues>()

  const openEdit = (row: CallerRow | 'new') => {
    setEditing(row)
    form.setFieldsValue(row === 'new'
      ? { name: '', description: '', routes: [], messages: true }
      : { name: row.name, description: row.description ?? '', routes: row.routes, messages: row.messages })
  }

  const save = async () => {
    const v = await form.validateFields()
    setSaving(true)
    try {
      if (editing === 'new') {
        setIssued(await post<Issued>('callers', v))
      } else if (editing) {
        await put(`callers/${encodeURIComponent(editing.name)}`, v)
        message.success(t('Saved; effective immediately', '已保存，立即生效'))
      }
      setEditing(null)
      reload()
    } catch (e) {
      message.error(errText(e))
    } finally {
      setSaving(false)
    }
  }

  const rotate = async (name: string) => {
    try {
      setIssued(await post<Issued>(`callers/${encodeURIComponent(name)}/rotate`))
      reload()
    } catch (e) {
      message.error(errText(e))
    }
  }

  const remove = async (name: string) => {
    try {
      await del(`callers/${encodeURIComponent(name)}`)
      message.success(t(`Deleted ${name}; its token stopped working immediately`, `已删除 ${name}，它的令牌立即失效`))
      reload()
    } catch (e) {
      message.error(errText(e))
    }
  }

  const routeOptions = [
    { value: '*', label: t('* (all routes)', '*（全部路由）') },
    ...(data?.knownRoutes ?? []).map((r) => ({ value: r, label: r })),
  ]

  return (
    <Card
      title={t('Callers', '调用方')}
      extra={canWrite && <Button type="primary" icon={<PlusOutlined />} onClick={() => openEdit('new')}>{t('New caller', '新建调用方')}</Button>}
    >
      {error && <Alert type="error" title={error} showIcon style={{ marginBottom: 12 }} />}
      <Typography.Paragraph type="secondary">
        {t('Services on the Linux server that call relay. Each service has its own token (request header X-Relay-Token). Only the SHA-256 of a token is stored; the token itself is shown once, when it is created or rotated. Changes take effect immediately, no restart needed. Current source: ',
          'Linux 上调用 relay 的服务。每个服务一个令牌（请求头 X-Relay-Token），令牌只保存 SHA-256，原文只在新建和轮换时显示一次。修改立即生效，不需要重启。当前来源：')}
        <Mono>{data?.source}</Mono>
        {data && !data.managedByFile && t(' (the first save creates callers.yml; after that the callers in server.yml are ignored)',
          '（第一次保存后会写入 callers.yml，之后 server.yml 里的 callers 不再生效）')}
      </Typography.Paragraph>
      {data && data.knownRoutes === null && (
        <Alert type="warning" showIcon style={{ marginBottom: 12 }}
          title={t('The agent has not reported its whitelist yet, so route names cannot be checked', 'agent 还没有上报白名单，无法检查路由名是否存在')} />
      )}
      <Table<CallerRow>
        size="small"
        rowKey="name"
        loading={loading && !data}
        dataSource={data?.callers ?? []}
        pagination={false}
        columns={[
          { title: t('Name', '名称'), dataIndex: 'name', width: 180, render: (n: string) => <b>{n}</b> },
          { title: t('Description', '说明'), dataIndex: 'description', render: (d: string | null) => d ?? <span style={{ color: '#999' }}>-</span> },
          {
            title: t('Proxy routes', '可用的转发路由'), dataIndex: 'routes', render: (_, c) => (
              <>
                {c.routes.length === 0 && <span style={{ color: '#999' }}>{t('no proxy access', '不能转发')}</span>}
                {c.routes.map((r) => (
                  <Tag key={r} color={c.unknownRoutes.includes(r) ? 'red' : 'blue'}>
                    {c.unknownRoutes.includes(r) && <Tooltip title={t('This route is not in the Mac whitelist', 'Mac 白名单里没有这个路由')}><WarningOutlined /> </Tooltip>}
                    {r}
                  </Tag>
                ))}
              </>
            ),
          },
          { title: t('Teams messages', '发 Teams 消息'), dataIndex: 'messages', width: 130, render: (m: boolean) => (m ? <Tag color="green">{t('allowed', '允许')}</Tag> : <Tag>{t('not allowed', '不允许')}</Tag>) },
          { title: t('Token fingerprint', '令牌指纹'), dataIndex: 'tokenFingerprint', width: 140, render: (f: string) => <Mono tip={t('First 12 characters of the token SHA-256, to tell tokens apart', '令牌 SHA-256 的前 12 位，用来核对是哪一个令牌')}>{f}</Mono> },
          ...(canWrite ? [{
            title: t('Actions', '操作'), key: 'ops', width: 250, render: (_: unknown, c: CallerRow) => (
              <Space size={4}>
                <Button size="small" icon={<EditOutlined />} onClick={() => openEdit(c)}>{t('Edit', '修改')}</Button>
                <Popconfirm title={t(`Rotate the token of ${c.name}?`, `轮换 ${c.name} 的令牌？`)}
                  description={t('The old token stops working immediately; configure the new one in the service right away.', '旧令牌立即失效，要尽快把新令牌配置到对应服务。')}
                  onConfirm={() => rotate(c.name)}>
                  <Button size="small" icon={<KeyOutlined />}>{t('Rotate token', '轮换令牌')}</Button>
                </Popconfirm>
                <Popconfirm title={t(`Delete ${c.name}?`, `删除 ${c.name}？`)} description={t('Its token stops working immediately.', '它的令牌立即失效。')}
                  okButtonProps={{ danger: true }} onConfirm={() => remove(c.name)}>
                  <Button size="small" danger icon={<DeleteOutlined />} />
                </Popconfirm>
              </Space>
            ),
          }] : []),
        ]}
      />

      <Modal
        open={editing !== null}
        title={editing === 'new' ? t('New caller', '新建调用方') : `${t('Edit caller', '修改调用方')} ${editing ? editing.name : ''}`}
        onCancel={() => setEditing(null)}
        onOk={save}
        okText={editing === 'new' ? t('Create and generate token', '创建并生成令牌') : t('Save', '保存')}
        cancelText={t('Cancel', '取消')}
        confirmLoading={saving}
        destroyOnHidden
      >
        <Form form={form} layout="vertical" preserve={false}>
          <Form.Item name="name" label={t('Name', '名称')} rules={[
            { required: true, message: t('Please enter a name', '请输入名称') },
            { pattern: /^[A-Za-z0-9_.-]{1,64}$/, message: t('Letters, digits, _ . - only, max 64 characters', '只能包含字母、数字、_ . -，最长 64 个字符') },
          ]}>
            <Input disabled={editing !== 'new'} placeholder={t('e.g. security-dashboard', '例如 security-dashboard')} />
          </Form.Item>
          <Form.Item name="description" label={t('Description', '说明')}>
            <Input placeholder={t('Which service, who owns it', '哪个服务、负责人')} />
          </Form.Item>
          <Form.Item name="routes" label={t('Proxy routes', '可用的转发路由')}
            extra={t('Leave empty for services that only send Teams messages. * means all routes (not recommended).', '只发 Teams 消息的服务留空即可。* 表示全部路由（不建议）。')}>
            <Select mode="tags" options={routeOptions} placeholder={t('Select or type a route name', '选择或输入路由名')} />
          </Form.Item>
          <Form.Item name="messages" label={t('May send Teams messages', '允许发 Teams 消息')} valuePropName="checked">
            <Switch />
          </Form.Item>
        </Form>
      </Modal>

      <Modal
        open={issued !== null}
        title={t(`Token for ${issued?.name}`, `${issued?.name} 的令牌`)}
        onCancel={() => setIssued(null)}
        footer={<Button type="primary" onClick={() => setIssued(null)}>{t('I have saved it', '我已保存')}</Button>}
        mask={{ closable: false }}
      >
        <Alert type="warning" showIcon style={{ marginBottom: 12 }}
          title={t('This token is shown only once', '令牌只显示这一次')}
          description={t('After closing this dialog it cannot be shown again; you can only rotate it. Configure it in the service now (request header X-Relay-Token). Treat it like a password: do not paste it into chats or commit it to a repository.',
            '关闭后无法再查看，只能重新轮换。请马上配置到对应服务（请求头 X-Relay-Token），当作密码保管，不要发到聊天群或写进代码仓库。')} />
        <Space.Compact style={{ width: '100%' }}>
          <Input readOnly value={issued?.token} style={{ fontFamily: 'monospace' }} />
          <Button icon={<CopyOutlined />} onClick={async () => {
            try {
              await navigator.clipboard.writeText(issued?.token ?? '')
              message.success(t('Copied', '已复制'))
            } catch {
              message.warning(t('The browser blocked copying; please select and copy it manually', '浏览器不允许复制，请手动选中复制'))
            }
          }}>{t('Copy', '复制')}</Button>
        </Space.Compact>
      </Modal>
    </Card>
  )
}
