# Diagnóstico ARE Genesis

- Núcleo 0.1.0
- Motor Wasmtime 51.0.0
- Perfil f2c53e9648cd44b7b3d39a5b98321d8139331623c2904403c842921651f5f74e
- Entorno Windows / x86_64 (local)
- Componente activo 7ad842f42f886d38f30cae0e5ba9cb70e680eb899b09bbce2431ff1a6a17cfb5

Las medianas comparan módulo y base dentro de la misma ejecución. Las simulaciones están identificadas por su adaptador o proveedor.

| Experimento | Proveedor | Resultado | Base (ns) | Candidato (ns) | Motivo |
| --- | --- | --- | ---: | ---: | --- |
| 1 | chat_remote | accepted | 13012 | 5475 | La salida fue exacta. Se alcanzó el umbral de latencia y de combustible. |

## Métricas del núcleo

- RSS del proceso en la consulta: 27574272 bytes
- CPU acumulada: 125 ms
- Tiempo de arranque y recuperación: 52 ms
