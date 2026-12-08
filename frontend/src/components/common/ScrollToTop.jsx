import { useEffect, useRef, useState } from 'react'
import { FiArrowUp } from 'react-icons/fi'

// How far down (px) the page must be scrolled before the button shows.
const SHOW_AFTER = 400

// Progress ring geometry (SVG units; the SVG scales with the button).
const SIZE = 56
const STROKE = 3
const RADIUS = (SIZE - STROKE) / 2
const CIRCUMFERENCE = 2 * Math.PI * RADIUS

/**
 * "Back to top" button, bottom-right, on every page.
 *
 * A ring around it fills as the page is read, so it also tells the user how
 * far down they are. Mounted once in App, so it covers the app screens and the
 * public pages alike, and stays hidden until the page has been scrolled.
 */
export default function ScrollToTop() {
  const [visible, setVisible] = useState(false)
  const [progress, setProgress] = useState(0) // 0..1 of the page scrolled
  const frame = useRef(0)

  useEffect(() => {
    const update = () => {
      frame.current = 0
      const y = window.scrollY
      const max = document.documentElement.scrollHeight - window.innerHeight
      setVisible(y > SHOW_AFTER)
      setProgress(max > 0 ? Math.min(1, y / max) : 0)
    }
    // At most one update per frame, however fast the scroll events arrive.
    const onScroll = () => {
      if (!frame.current) frame.current = requestAnimationFrame(update)
    }
    update()
    window.addEventListener('scroll', onScroll, { passive: true })
    window.addEventListener('resize', onScroll)
    return () => {
      window.removeEventListener('scroll', onScroll)
      window.removeEventListener('resize', onScroll)
      if (frame.current) cancelAnimationFrame(frame.current)
    }
  }, [])

  const goTop = () => {
    // Respect "reduce motion": jump instead of animating.
    const reduce = window.matchMedia?.('(prefers-reduced-motion: reduce)').matches
    window.scrollTo({ top: 0, behavior: reduce ? 'auto' : 'smooth' })
  }

  const percent = Math.round(progress * 100)

  return (
    <button
      type="button"
      className={`scroll-top ${visible ? 'is-visible' : ''}`}
      onClick={goTop}
      aria-label={`Back to top (${percent}% scrolled)`}
      tabIndex={visible ? 0 : -1}
      aria-hidden={!visible}
    >
      <span className="scroll-top__label">Back to top</span>
      <span className="scroll-top__dial">
        <svg className="scroll-top__ring" viewBox={`0 0 ${SIZE} ${SIZE}`} aria-hidden="true">
          <defs>
            <linearGradient id="scrollTopGrad" x1="0" y1="0" x2="1" y2="1">
              <stop offset="0%" stopColor="#62bcff" />
              <stop offset="100%" stopColor="#2b8fd8" />
            </linearGradient>
          </defs>
          <circle className="scroll-top__track" cx={SIZE / 2} cy={SIZE / 2} r={RADIUS}
                  strokeWidth={STROKE} fill="none" />
          <circle className="scroll-top__progress" cx={SIZE / 2} cy={SIZE / 2} r={RADIUS}
                  strokeWidth={STROKE} fill="none" stroke="url(#scrollTopGrad)"
                  strokeLinecap="round"
                  strokeDasharray={CIRCUMFERENCE}
                  strokeDashoffset={CIRCUMFERENCE * (1 - progress)} />
        </svg>
        <span className="scroll-top__core">
          <FiArrowUp size={18} strokeWidth={2.5} />
        </span>
      </span>
    </button>
  )
}
