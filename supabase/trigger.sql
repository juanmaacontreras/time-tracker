-- Trigger que llama a la Edge Function cuando cambia cualquier bucket.
--
-- Correr esto UNA VEZ en el SQL Editor del dashboard de Supabase, reemplazando antes
-- el valor de PUSH_SECRET por el mismo string que se cargó como secret de la función.
--
-- net.http_post es asincrónico (fire and forget): el INSERT/UPDATE no espera a que el
-- push salga, así que sincronizar desde la app no se vuelve más lento por esto.

create extension if not exists pg_net with schema extensions;

create or replace function public.notify_bucket_change()
returns trigger
language plpgsql
security definer
as $$
declare
  body jsonb := jsonb_build_object('user_key', new.user_key, 'by', new.data->>'by', 'urgent', false);
  run jsonb := new.data->'run';
  was jsonb;
  closed jsonb;
begin
  -- No son datos de un perfil: no despiertan a nadie.
  if new.user_key like '%::devices' or new.user_key like '%::index' or new.user_key like '%::atril' then
    return new;
  end if;
  -- Si cambió el cronómetro, el aviso es urgente y lo lleva adentro, con la sesión que se
  -- cerró en ese mismo cambio. Si algo viene raro, sale el aviso común: esto nunca puede
  -- hacer fallar la escritura.
  begin
    if tg_op = 'UPDATE' then was := old.data->'run'; end if;
    if run->>'changedAt' is distinct from was->>'changedAt' then
      select coalesce(jsonb_agg(s), '[]'::jsonb) into closed
      from jsonb_array_elements(new.data->'sessions') s
      where abs((s->>'updatedAt')::numeric - (run->>'changedAt')::numeric) <= 50;
      body := body || jsonb_build_object('urgent', true, 'run', run, 'sessions', closed);
    end if;
  exception when others then null;
  end;
  perform net.http_post(
    url := 'https://rjjrudenrxixofwhsknk.supabase.co/functions/v1/push-on-change',
    headers := jsonb_build_object(
      'Content-Type', 'application/json',
      -- CAMBIAR: mismo valor que el secret PUSH_SECRET de la Edge Function.
      'x-push-secret', 'PONER_ACA_EL_PUSH_SECRET'
    ),
    body := body
  );
  return new;
end;
$$;

drop trigger if exists buckets_push on public.buckets;

create trigger buckets_push
after insert or update on public.buckets
for each row execute function public.notify_bucket_change();
