import { Link } from 'react-router';

export function NotFoundPage() {
  return (
    <div className="list-page">
      <h1 className="display">Nothing here</h1>
      <p className="lede">This address is not part of Concord.</p>
      <Link to="/" className="button button--quiet">
        Open the catalogue
      </Link>
    </div>
  );
}
