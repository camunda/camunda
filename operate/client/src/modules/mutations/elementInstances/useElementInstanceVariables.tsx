/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useMutation, useQueryClient} from '@tanstack/react-query';
import {updateElementInstanceVariables} from 'modules/api/v2/elementInstances/updateElementInstanceVariables';
import type {ElementInstance} from '@camunda/camunda-api-zod-schemas/8.9';
import {searchVariables} from 'modules/api/v2/variables/searchVariables';
import {getVariable} from 'modules/api/v2/variables/getVariable';
import {queryKeys} from 'modules/queries/queryKeys';
import isEqual from 'lodash/isEqual';

const isSameJson = (a: string, b: string) => {
  try {
    return isEqual(JSON.parse(a), JSON.parse(b));
  } catch {
    return a === b;
  }
};

function useElementInstanceVariables(
  elementInstanceKey: ElementInstance['elementInstanceKey'],
  processInstanceKey: ElementInstance['processInstanceKey'],
) {
  const queryClient = useQueryClient();

  return useMutation<
    void,
    {status: number; statusText: string},
    {name: string; value: string; variableKey?: string}
  >({
    mutationFn: async (variable) => {
      const response = await updateElementInstanceVariables(
        elementInstanceKey,
        {
          variables: {[variable.name]: JSON.parse(variable.value)},
          local: true,
        },
      );

      if (!response.ok) {
        throw {
          status: response.status,
          statusText: response.statusText,
        };
      }

      if (variable.variableKey !== undefined) {
        const savedVariable = await queryClient.fetchQuery({
          queryKey: queryKeys.variable.saved(variable.variableKey),
          queryFn: async () => {
            const {response, error} = await getVariable(variable.variableKey!);

            if (error) {
              throw new Error(error.response?.statusText);
            }

            if (!isSameJson(response.value, variable.value)) {
              throw new Error('Variable not updated yet');
            }

            return response;
          },
          retry: true,
          retryDelay: 1000,
          staleTime: 0,
          gcTime: 0,
        });

        queryClient.setQueryData(
          queryKeys.variable.get(variable.variableKey),
          savedVariable,
        );
      } else {
        await queryClient.fetchQuery({
          queryKey: queryKeys.variables.searchWithFilter({
            processInstanceKey,
            scopeKey: elementInstanceKey,
            name: variable.name,
          }),
          queryFn: async () => {
            const {response, error} = await searchVariables({
              filter: {
                name: variable.name,
                processInstanceKey,
                scopeKey: elementInstanceKey,
              },
            });

            if (error) {
              throw new Error(error.response?.statusText);
            }

            if (response.items.length === 0) {
              throw new Error('Variable not found');
            }

            return response;
          },
          retry: true,
          retryDelay: 1000,
        });
      }

      return;
    },
  });
}

export {useElementInstanceVariables};
