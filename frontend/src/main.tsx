import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { HashRouter, Route, Routes } from 'react-router-dom'
import './styles.css'
import { Layout } from './components/Layout'
import { Overview } from './pages/Overview'
import { Requests } from './pages/Requests'
import { Playground } from './pages/Playground'
import { Cache } from './pages/Cache'
import { Drills } from './pages/Drills'
import { Settings } from './pages/Settings'

// HashRouter: works when served as static files from Spring Boot (/app/) with no server-side routing.
createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <HashRouter>
      <Routes>
        <Route element={<Layout />}>
          <Route index element={<Overview />} />
          <Route path="requests" element={<Requests />} />
          <Route path="playground" element={<Playground />} />
          <Route path="cache" element={<Cache />} />
          <Route path="drills" element={<Drills />} />
          <Route path="settings" element={<Settings />} />
        </Route>
      </Routes>
    </HashRouter>
  </StrictMode>,
)
