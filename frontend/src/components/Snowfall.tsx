import { useEffect, useRef } from 'react'

interface Snowflake {
  x: number
  y: number
  radius: number
  speed: number
  drift: number
  phase: number
  opacity: number
}

export default function Snowfall() {
  const canvasRef = useRef<HTMLCanvasElement>(null)

  useEffect(() => {
    const canvas = canvasRef.current
    const context = canvas?.getContext('2d')

    if (!canvas || !context) return

    const reducedMotion = window.matchMedia(
      '(prefers-reduced-motion: reduce)',
    )

    if (reducedMotion.matches) return

    let width = window.innerWidth
    let height = window.innerHeight
    let animationFrame = 0
    let lastFrameTime = 0
    let snowflakes: Snowflake[] = []

    const createSnowflake = (): Snowflake => ({
      x: Math.random() * width,
      y: Math.random() * height,
      radius: 0.7 + Math.random() * 1.8,
      speed: 12 + Math.random() * 25,
      drift: -7 + Math.random() * 14,
      phase: Math.random() * Math.PI * 2,
      opacity: 0.2 + Math.random() * 0.5,
    })

    const resizeCanvas = () => {
      width = window.innerWidth
      height = window.innerHeight

      const pixelRatio = Math.min(window.devicePixelRatio || 1, 1.5)

      canvas.width = Math.round(width * pixelRatio)
      canvas.height = Math.round(height * pixelRatio)

      context.setTransform(pixelRatio, 0, 0, pixelRatio, 0, 0)

      const particleCount = Math.min(
        90,
        Math.max(24, Math.floor((width * height) / 19000)),
      )

      snowflakes = Array.from(
        { length: particleCount },
        createSnowflake,
      )
    }

    const animate = (timestamp: number) => {
      if (document.hidden) {
        animationFrame = 0
        return
      }

      // Limit animation to approximately 30 frames per second.
      if (timestamp - lastFrameTime < 1000 / 30) {
        animationFrame = window.requestAnimationFrame(animate)
        return
      }

      const deltaTime =
        lastFrameTime === 0
          ? 1 / 30
          : Math.min((timestamp - lastFrameTime) / 1000, 0.05)

      lastFrameTime = timestamp

      context.clearRect(0, 0, width, height)

      for (const flake of snowflakes) {
        flake.y += flake.speed * deltaTime

        flake.x +=
          (flake.drift +
            Math.sin(timestamp * 0.0005 + flake.phase) * 4) *
          deltaTime

        if (flake.y > height + 5) {
          flake.y = -5
          flake.x = Math.random() * width
        }

        if (flake.x < -5) {
          flake.x = width + 5
        } else if (flake.x > width + 5) {
          flake.x = -5
        }

        context.beginPath()
        context.arc(flake.x, flake.y, flake.radius, 0, Math.PI * 2)
        context.fillStyle = `rgba(235, 239, 255, ${flake.opacity})`
        context.fill()
      }

      animationFrame = window.requestAnimationFrame(animate)
    }

    const startAnimation = () => {
      if (animationFrame !== 0 || document.hidden || reducedMotion.matches) {
        return
      }

      lastFrameTime = 0
      animationFrame = window.requestAnimationFrame(animate)
    }

    const stopAnimation = () => {
      if (animationFrame !== 0) {
        window.cancelAnimationFrame(animationFrame)
        animationFrame = 0
      }

      context.clearRect(0, 0, width, height)
    }

    const handleVisibilityChange = () => {
      if (document.hidden) {
        stopAnimation()
      } else {
        startAnimation()
      }
    }

    const handleMotionPreference = () => {
      if (reducedMotion.matches) {
        stopAnimation()
      } else {
        startAnimation()
      }
    }

    resizeCanvas()
    startAnimation()

    window.addEventListener('resize', resizeCanvas, { passive: true })
    document.addEventListener('visibilitychange', handleVisibilityChange)
    reducedMotion.addEventListener('change', handleMotionPreference)

    return () => {
      stopAnimation()
      window.removeEventListener('resize', resizeCanvas)
      document.removeEventListener('visibilitychange', handleVisibilityChange)
      reducedMotion.removeEventListener('change', handleMotionPreference)
    }
  }, [])

  return (
    <canvas
      ref={canvasRef}
      aria-hidden="true"
      className="pointer-events-none fixed inset-0 z-[40] h-full w-full"
    />
  )
}