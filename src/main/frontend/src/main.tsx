import { StrictMode, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { App as AntApp, ConfigProvider } from 'antd'
import zhCN from 'antd/locale/zh_CN'
import enUS from 'antd/locale/en_US'
import App from './App'
import { takeTokenFromHash } from './api'
import { getLang, Lang, LangContext, storeLang } from './i18n'

takeTokenFromHash()

function Root() {
  const [lang, setLangState] = useState<Lang>(getLang())
  const setLang = (l: Lang) => {
    storeLang(l)
    document.documentElement.lang = l === 'zh' ? 'zh-CN' : 'en'
    setLangState(l)
  }
  document.documentElement.lang = lang === 'zh' ? 'zh-CN' : 'en'
  return (
    <LangContext.Provider value={{ lang, setLang }}>
      <ConfigProvider locale={lang === 'zh' ? zhCN : enUS} theme={{ token: { borderRadius: 6 } }}>
        <AntApp>
          <App />
        </AntApp>
      </ConfigProvider>
    </LangContext.Provider>
  )
}

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <Root />
  </StrictMode>,
)
