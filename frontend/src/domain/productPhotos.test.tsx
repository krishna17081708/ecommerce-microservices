import { render } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { ProductPhoto } from '../components/ProductPhoto';
import { photoFor } from './productPhotos';

describe('product photos', () => {
  it('every product in the demo seed has a photo', () => {
    // ids from inventory-service/src/main/resources/db/seed/V1_1__seed_demo_products.sql
    for (const id of ['tshirt-blue', 'cap-black', 'mug-concord', 'hoodie-grey', 'sneakers-flash']) expect(photoFor(id), id).not.toBeNull();
  });

  it('a product without a photo gets an initial plate, not a broken image', () => {
    const { container } = render(<ProductPhoto productId="desk-lamp" name="Desk Lamp" />);
    expect(container.querySelector('img')).toBeNull();
    expect(container.textContent).toBe('D');
  });
});
