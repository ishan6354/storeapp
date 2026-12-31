import Snowfall from '../../components/Snowfall'
import { Route, Routes, useLocation } from 'react-router'
import ProtectedRoute from '../../features/auth/components/ProtectedRoute'

import LoginPage from '../../features/auth/pages/LoginPage'
import RegisterPage from '../../features/auth/pages/RegisterPage'

import HomePage from '../../features/dashboard/pages/HomePage'
import LandingPage from '../../features/landing/pages/LandingPage'
import FilesPage from '../../features/files/pages/FilesPage'
import AiActivityPage from '../../features/ai/pages/AiActivityPage'
import RagSearchPage from '../../features/ai/pages/RagSearchPage'
import AiToolsPage from '../../features/ai/pages/AiToolsPage'

import NotFoundPage from '../../features/not-found/NotFoundPage'

export function AppRouter() {
  const location = useLocation()
  return (
    <div className="relative min-h-screen">
      <Snowfall />

      <div key={location.pathname} className="storeapp-page-transition">
<Routes>
      <Route path="/login" element={<LoginPage />} />

      <Route path="/register" element={<RegisterPage />} />

      <Route path="/" element={<LandingPage />} />

      <Route
        path="/dashboard"
        element={
          <ProtectedRoute>
            <HomePage />
          </ProtectedRoute>
        }
      />

      <Route
        path="/files"
        element={
          <ProtectedRoute>
            <FilesPage />
          </ProtectedRoute>
        }
      />

      <Route
        path="/ai/activity"
        element={
          <ProtectedRoute>
            <AiActivityPage />
          </ProtectedRoute>
        }
      />

      <Route
        path="/ai/search"
        element={
          <ProtectedRoute>
            <RagSearchPage />
          </ProtectedRoute>
        }
      />
            <Route
        path="/ai/tools"
        element={
          <ProtectedRoute>
            <AiToolsPage />
          </ProtectedRoute>
        }
      />
      <Route path="*" element={<NotFoundPage />} />
    </Routes>
      </div>
    </div>
  )
}
