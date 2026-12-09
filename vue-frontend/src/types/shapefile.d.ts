/**
 * shapefile 包未自带类型声明（官方也无 @types/shapefile），
 * 这里只声明项目实际用到的 open()/read() 最小接口。
 */
declare module 'shapefile' {
  export interface ShapefileSource {
    read(): Promise<{ done: boolean; value?: unknown }>
  }

  export function open(
    shp: string | ArrayBuffer,
    dbf?: string | ArrayBuffer,
    options?: Record<string, unknown>,
  ): Promise<ShapefileSource>
}