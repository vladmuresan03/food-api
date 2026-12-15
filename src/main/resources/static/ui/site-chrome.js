// FoodFinder Cluj — Unified responsive site header controller
// Follows Modern Web Guidance: single semantic navigation tree measured via ResizeObserver,
// native popover when narrow, inline row when wide, scroll-hide fallback where scroll-state is unsupported.

const header = document.querySelector('.ff-site-header');
if (header) {
    const inner = header.querySelector('.ff-header-inner');
    const menu = header.querySelector('#ff-site-menu');
    const menuBtn = header.querySelector('.ff-menu-btn');

    // Graceful fallback for older browsers without native Popover API
    const supportsPopover = Object.hasOwn(HTMLElement.prototype, 'popover');
    if (!supportsPopover && menu && menuBtn) {
        menuBtn.addEventListener('click', () => {
            if (header.classList.contains('is-wide')) return;
            const open = menu.classList.toggle(':popover-open');
            menuBtn.setAttribute('aria-expanded', String(open));
        });
        document.addEventListener('click', (e) => {
            if (!header.contains(e.target) && menu.classList.contains(':popover-open')) {
                menu.classList.remove(':popover-open');
                menuBtn.setAttribute('aria-expanded', 'false');
            }
        });
        document.addEventListener('keydown', (e) => {
            if (e.key === 'Escape' && menu.classList.contains(':popover-open')) {
                menu.classList.remove(':popover-open');
                menuBtn.setAttribute('aria-expanded', 'false');
                menuBtn.focus();
            }
        });
    }

    let lastCollapsedWidth = 0;
    let rafId = 0;

    function syncLayout(force = false) {
        if (!inner || !menu) return;
        const currentWidth = header.clientWidth;
        const currentlyWide = header.classList.contains('is-wide');
        if (!force && !currentlyWide && currentWidth <= lastCollapsedWidth) {
            return;
        }

        const wasOpen = supportsPopover
            ? menu.matches(':popover-open')
            : menu.classList.contains(':popover-open');

        header.classList.add('is-measuring');
        header.classList.add('is-wide');
        menu.removeAttribute('popover');

        const fitsInline = inner.scrollWidth <= inner.clientWidth + 1;

        if (!fitsInline) {
            header.classList.remove('is-wide');
            menu.setAttribute('popover', 'auto');
            lastCollapsedWidth = currentWidth;
            if (wasOpen) {
                if (supportsPopover && typeof menu.showPopover === 'function') {
                    try { menu.showPopover(); } catch { /* ignore */ }
                } else {
                    menu.classList.add(':popover-open');
                }
            }
        } else {
            lastCollapsedWidth = 0;
            menu.classList.remove(':popover-open');
        }

        cancelAnimationFrame(rafId);
        rafId = requestAnimationFrame(() => header.classList.remove('is-measuring'));
    }

    syncLayout(true);
    if (typeof ResizeObserver === 'function') {
        const ro = new ResizeObserver(() => syncLayout(false));
        ro.observe(header);
        if (menu) ro.observe(menu);
    } else {
        window.addEventListener('resize', () => syncLayout(true), { passive: true });
    }
    if (document.fonts && document.fonts.ready) {
        document.fonts.ready.then(() => syncLayout(true)).catch(() => {});
    }

    // Fallback for hiding sticky header on scroll down where CSS scroll-state is not yet supported
    if (!CSS.supports('container-type', 'scroll-state')) {
        let lastY = window.scrollY;
        window.addEventListener('scroll', () => {
            const maxY = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
            const y = Math.max(0, Math.min(window.scrollY, maxY));
            if (Math.abs(y - lastY) < 6) return;
            const menuOpen = menu && (supportsPopover ? menu.matches(':popover-open') : menu.classList.contains(':popover-open'));
            if (menuOpen) {
                header.classList.remove('is-hidden');
            } else {
                header.classList.toggle('is-hidden', y > lastY && y > header.offsetHeight + 16);
            }
            lastY = y;
        }, { passive: true });
    }
}
