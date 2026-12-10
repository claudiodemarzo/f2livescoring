import type { ComponentChildren } from 'preact';
import { useEffect, useRef } from 'preact/hooks';

interface NativeDialogProps {
  open: boolean;
  onClose: () => void;
  titleId?: string;
  ariaLabel?: string;
  variant?: 'modal' | 'fullscreen' | 'drawer';
  closedBy?: 'any' | 'closerequest' | 'none';
  children: ComponentChildren;
}

/**
 * Native HTML <dialog> modal wrapper following Modern Web Guidance:
 * uses showModal() for built-in top-layer, inert backdrop, focus containment & return,
 * with pointer-bounds light-dismiss fallback where closedBy is unsupported (Safari).
 */
export function NativeDialog({
  open,
  onClose,
  titleId,
  ariaLabel,
  variant = 'modal',
  closedBy = 'any',
  children,
}: NativeDialogProps) {
  const ref = useRef<HTMLDialogElement>(null);
  const openRef = useRef(open);
  openRef.current = open;

  useEffect(() => {
    const el = ref.current;
    if (!el) return;

    if (open && !el.open) {
      el.showModal();
    } else if (!open && el.open) {
      el.close();
    }
  }, [open]);

  useEffect(() => {
    const el = ref.current;
    if (!el) return;

    const onCancel = (e: Event) => {
      if (closedBy === 'none') {
        e.preventDefault();
        return;
      }
      e.preventDefault();
      onClose();
    };

    const onNativeClose = () => {
      el.returnValue = '';
      if (!openRef.current) return;
      if (closedBy === 'none') {
        // Chromium's rapid double-Escape intervention bypasses cancel preventDefault();
        // re-open locked modal dialogs so underlying judge controls stay protected (AUD-18).
        try {
          if (!el.open) el.showModal();
        } catch {
          // ignore if detached
        }
        return;
      }
      onClose();
    };

    el.addEventListener('cancel', onCancel);
    el.addEventListener('close', onNativeClose);

    // Light-dismiss fallback when closedBy="any" and browser lacks native closedBy
    let pressedOutside = false;
    const isOutside = (e: PointerEvent) => {
      const r = el.getBoundingClientRect();
      return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
    };
    const onPointerDown = (e: PointerEvent) => {
      if (closedBy === 'any') pressedOutside = isOutside(e);
    };
    const onPointerUp = (e: PointerEvent) => {
      if (closedBy === 'any' && pressedOutside && isOutside(e)) {
        onClose();
      }
      pressedOutside = false;
    };

    el.addEventListener('pointerdown', onPointerDown);
    el.addEventListener('pointerup', onPointerUp);

    return () => {
      el.removeEventListener('cancel', onCancel);
      el.removeEventListener('close', onNativeClose);
      el.removeEventListener('pointerdown', onPointerDown);
      el.removeEventListener('pointerup', onPointerUp);
    };
  }, [closedBy, onClose, open]);

  const className =
    variant === 'drawer'
      ? 'f2-drawer'
      : variant === 'fullscreen'
        ? 'f2-dialog f2-dialog-fullscreen'
        : 'f2-dialog';

  return (
    <dialog
      ref={ref}
      class={className}
      aria-labelledby={titleId}
      aria-label={titleId ? undefined : ariaLabel}
      {...({ closedby: closedBy } as Record<string, string>)}
    >
      {open ? children : null}
    </dialog>
  );
}
