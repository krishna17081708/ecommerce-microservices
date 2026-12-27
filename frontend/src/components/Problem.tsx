import { describeError } from '../domain/errors';

export function Problem({
  error,
  context,
  onRetry,
}: {
  error: Error;
  context?: 'order' | 'load' | 'auth';
  onRetry?: () => void;
}) {
  const { title, body } = describeError(error, context);
  return (
    <div className="problem" role="alert">
      <p className="problem__title">{title}</p>
      <p className="problem__body">{body}</p>
      {onRetry && (
        <button type="button" className="button button--quiet" onClick={onRetry}>
          Try again
        </button>
      )}
    </div>
  );
}
