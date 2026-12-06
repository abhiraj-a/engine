export default function Panel({ title, desc, children, className = '', actions = null }) {
  return (
    <section className={`panel ${className}`}>
      {title && (
        <header className="panel-title">
          <span className="panel-name">{title}</span>
          {desc && (
            <span className="info" tabIndex={0}>
              i<span className="tip">{desc}</span>
            </span>
          )}
          {actions}
        </header>
      )}
      <div className="panel-body">{children}</div>
    </section>
  )
}
