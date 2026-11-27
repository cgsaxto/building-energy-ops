/** Pages not built yet (Phase 7a-3 and 7b). */
export function Placeholder({ title }: { title: string }) {
  return (
    <section className="page">
      <h1>{title}</h1>
      <p className="muted">This page comes in a later step of Phase 7.</p>
    </section>
  );
}
