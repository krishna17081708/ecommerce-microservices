import { photoFor } from '../domain/productPhotos';

/**
 * A catalogue plate: the product photo in a 4:5 frame with a hairline edge. Decorative (alt=""),
 * because the product name always sits next to it. Without a photo, the plate shows the name's initial.
 */
export function ProductPhoto({ productId, name, size = 'plate' }: { productId: string; name: string; size?: 'plate' | 'thumb' }) {
  const photo = photoFor(productId);
  return (
    <span className={`photo photo--${size}${photo ? '' : ' photo--none'}`}>
      {photo ? (
        <img src={photo.src} alt="" loading="lazy" decoding="async" style={{ objectPosition: photo.focus, transformOrigin: photo.focus, transform: photo.zoom ? `scale(${photo.zoom})` : undefined }} />
      ) : (
        <span className="photo__initial" aria-hidden="true">
          {name.trim().charAt(0)}
        </span>
      )}
    </span>
  );
}
