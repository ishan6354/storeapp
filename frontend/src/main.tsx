import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { BrowserRouter } from 'react-router'

import App from './App'
import { AppProviders } from './app/providers/AppProviders'

import './index.css'

const rootElement = document.getElementById('root')

if (!rootElement) {
    throw new Error('Root element was not found.')
}

createRoot(rootElement).render(
    <StrictMode>
        <AppProviders>
            <BrowserRouter>
                <App />
            </BrowserRouter>
        </AppProviders>
    </StrictMode>,
)