import type { components, operations } from './schema'

export type Schema<Name extends keyof components['schemas']> = components['schemas'][Name]

type Operation = keyof operations
export type Path<Name extends Operation> = NonNullable<operations[Name]['parameters']['path']>
export type Query<Name extends Operation> = NonNullable<operations[Name]['parameters']['query']>
type RequestContent<Name extends Operation> = NonNullable<operations[Name]['requestBody']>['content']
export type Body<Name extends Operation> = RequestContent<Name> extends { 'application/json': infer Data } ? Data : never
export type Multipart<Name extends Operation> = RequestContent<Name> extends { 'multipart/form-data': infer Data } ? Data : never
type Success<Name extends Operation> = operations[Name]['responses'][Extract<keyof operations[Name]['responses'], 200 | 201 | 204>]
export type Result<Name extends Operation> = Success<Name> extends { content: { 'application/json': infer Data } } ? Data : void
