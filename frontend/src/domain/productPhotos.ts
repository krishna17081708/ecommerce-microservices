import capBlack from '../assets/products/cap-black.jpg';
import hoodieGrey from '../assets/products/hoodie-grey.jpg';
import mugConcord from '../assets/products/mug-concord.jpg';
import sneakersFlash from '../assets/products/sneakers-flash.jpg';
import tshirtBlue from '../assets/products/tshirt-blue.jpg';

/**
 * Product photos live in the frontend, matched by product id: the Inventory API has no image field.
 * A product the API returns without an entry here (e.g. one added later) is shown without a photo.
 * `focus` is the CSS object-position that keeps the product inside the 4:5 crop; `zoom` (optional) enlarges
 * the photo around that point when the product is small in the frame.
 * Sources and photographers: src/assets/products/CREDITS.md (Pexels license).
 */
export interface ProductPhoto {
  src: string;
  focus: string;
  zoom?: number;
}

const PHOTOS: Record<string, ProductPhoto> = {
  'cap-black': { src: capBlack, focus: '50% 30%' },
  'hoodie-grey': { src: hoodieGrey, focus: '50% 55%', zoom: 1.35 },
  'mug-concord': { src: mugConcord, focus: '50% 55%' },
  'tshirt-blue': { src: tshirtBlue, focus: '50% 35%' },
  'sneakers-flash': { src: sneakersFlash, focus: '55% 15%', zoom: 1.2 },
};

export function photoFor(productId: string): ProductPhoto | null {
  return PHOTOS[productId] ?? null;
}
